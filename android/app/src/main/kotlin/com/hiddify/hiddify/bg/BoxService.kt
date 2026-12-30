package com.hiddify.hiddify.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import com.hiddify.hiddify.AppCrashRecorder
import com.hiddify.hiddify.Application
import com.hiddify.hiddify.R
import com.hiddify.hiddify.Settings
import com.hiddify.hiddify.constant.Action
import com.hiddify.hiddify.constant.Alert
import com.hiddify.hiddify.constant.Status
import com.hiddify.hiddify.widget.HomeWidget
import com.hiddify.hiddify.utils.coreSetupOptions
import com.hiddify.hiddify.utils.GrpcClientProvider
import com.hiddify.core.api.v2.hcore.ChangeHiddifySettingsRequest
import com.hiddify.core.api.v2.hcore.GrpcCoreClient
import com.hiddify.core.api.v2.hcore.MessageType

import com.hiddify.core.redirectStderr
import com.hiddify.core.cancelStart as coreCancelStart
import com.hiddify.core.clearCoreStoppedListener
import com.hiddify.core.close as coreClose
import com.hiddify.core.pause as corePause
import com.hiddify.core.setCoreStoppedListener
import com.hiddify.core.getServerPublicKey
import com.hiddify.core.setupWithPlatform
import com.hiddify.core.start as coreStart
import com.hiddify.core.stop as coreStop
import com.hiddify.core.wake as coreWake
import com.hiddify.core.CoreStoppedListener
import com.hiddify.core.Notification


import com.hiddify.core.PlatformInterface
import com.hiddify.hiddify.BuildConfig
import com.hiddify.hiddify.MainActivity
import com.hiddify.hiddify.constant.Bugs
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File

class BoxService(
        private val service: Service,
        private val platformInterface: PlatformInterface
)  {

    companion object {
        private const val TAG = "A/BoxService"

        // The running service's platform interface. The core keeps one per process, and the front
        // core's setup would replace it with null, so MethodHandler passes this one instead.
        @Volatile
        var activePlatformInterface: PlatformInterface? = null
            private set

        private var initializeOnce = false
        private lateinit var workingDir: File
        private fun initialize() {
            System.setProperty("GODEBUG", "efence=1,stacktraceback=2");
            System.setProperty("GOGC", "off");
            if (initializeOnce) return
            val baseDir = Application.application.filesDir

            baseDir.mkdirs()
            workingDir = Application.application.getExternalFilesDir(null) ?: return
            workingDir.mkdirs()
            val tempDir = Application.application.cacheDir
            tempDir.mkdirs()
            Log.d(TAG, "base dir: ${baseDir.path}")
            Log.d(TAG, "working dir: ${workingDir.path}")
            Log.d(TAG, "temp dir: ${tempDir.path}")

            // The app's UI sets these when it starts; a tile or a shortcut can start the service
            // before that, on a fresh install, and the default "./" would make the core open its
            // log on the read-only root of the process.
            val logDir = if (Settings.workingDir == "./") workingDir.path else Settings.workingDir
            redirectStderr(File(logDir, "stderr.log").path)
            initializeOnce = true
            return
        }

        /**
         * The start intent's extra: whether the service starts the core itself. A start says it
         * for itself: it was a persisted setting that every entry point had to set (the app
         * cleared it, the tile, the shortcut and always-on set it), and a start that forgot left
         * the service without a core, on "Connecting". A start without the extra is the system's
         * (always-on, a restart), with no app to start the core: the service starts it.
         */
        const val EXTRA_START_CORE = "com.hiddify.app.START_CORE"
        internal const val EXTRA_PRE_TUN_SSO = "com.hiddify.app.PRE_TUN_SSO"

        // Main thread only. A queued start intent is not authorization after Stop or Activity destruction.
        private var requestedPreTunSso: Int? = null

        internal fun canRequestPreTunSso() = current == null && requestedPreTunSso == null &&
            Settings.serviceClass() == VPNService::class.java && GrpcClientProvider.usesMutualTls &&
            !KillSwitch.on && !Settings.killSwitchBlocked && VPNService.boundService?.let {
                !it.blocking && it.allowsPreTunSso()
            } == true

        internal fun requestPreTunSso(id: Int) { requestedPreTunSso = id }

        internal fun revokePreTunSsoRequest() { requestedPreTunSso = null }

        internal fun preTunSsoReady(id: Int): Boolean = current?.let {
            it.preTunSsoId == id && it.preTunSsoReady && it.status.value == Status.Starting && it.preTunSsoAllowed()
        } == true

        internal fun authorizePreTunActivation(id: Int): Boolean {
            val pending = current ?: return false
            synchronized(pending.preTunLock) {
                if (pending.preTunSsoId != id || pending.preTunCancelled || !pending.preTunSsoAllowed() ||
                    !pending.preTunBeforeDeadline() ||
                    !pending.preTunNetworkUnchanged()) return false
                pending.preTunAnswerForwarded = true
                return true
            }
        }

        internal fun commitPreTunActivation(id: Int): Boolean = current?.commitOpenedTun(id) == true

        internal fun cancelPreTunSso(id: Int): Boolean {
            if (requestedPreTunSso == id) {
                requestedPreTunSso = null
                return true
            }
            val pending = current ?: return false
            synchronized(pending.preTunLock) {
                if (!PreTunSso.canCancel(pending.preTunSsoId, id, pending.preTunCancelled) ||
                    pending.status.value != Status.Starting) return false
                pending.preTunCancelled = true
            }
            // Don't release a block if a policy changed while the sign-in was open.
            pending.stopService(byUser = false)
            return true
        }

        /** In the base folder: the app's options as they are now ([sendStartOptions]). */
        const val START_OPTIONS_FILE = "core_start_options.json"

        /**
         * The service with a connection, up or on its way: one at a time, as the core is one per
         * process. Main thread.
         */
        private var current: BoxService? = null

        /** The start intent's extra of [move]: the service first stops the one [current]. */
        private const val EXTRA_MOVE = "com.hiddify.app.MOVE"

        /**
         * Moves the connection to the service of the mode now set ([Settings.serviceClass]): VPN
         * and proxy only are two services. The running one calls it when the mode changes
         * while no app UI runs (the widget's tap): an app UI that runs moves the connection
         * itself, stopping and starting it, and asks for the VPN permission when it must
         * (ConfigOptionNotifier). The new one is started while the old one is still in the
         * foreground, which lets a foreground service start from the background; it stops the
         * old one first and starts the core itself ([sendStartOptions]). Nothing to move: nothing
         * done. Main thread.
         */
        private fun move() {
            if (MainActivity.uiRunning) return
            val old = current ?: return
            if (old.stagedSession) return
            if (old.service.javaClass == Settings.serviceClass()) return
            val intent = Intent(Application.application, Settings.serviceClass())
                .putExtra(EXTRA_START_CORE, true)
                .putExtra(EXTRA_MOVE, true)
            try {
                ContextCompat.startForegroundService(Application.application, intent)
            } catch (e: Exception) {
                Log.e(TAG, "cannot move to the mode's service", e)
            }
        }

        /** Starts the service; [startCore] when no app UI starts the core over gRPC. */
        fun start(startCore: Boolean) {
            val intent = runBlocking {
                withContext(Dispatchers.IO) {
                    Intent(Application.application, Settings.serviceClass())
                }
            }.putExtra(EXTRA_START_CORE, startCore)
            // Android 12+ refuses a foreground start from the background with an exception; the
            // callers (boot receiver, tile, shortcut) have nobody to report it to.
            try {
                ContextCompat.startForegroundService(Application.application, intent)
            } catch (e: Exception) {
                Log.e(TAG, "cannot start the service", e)
            }
        }

        /** The stop broadcast's extra; without it the stop is the user's. */
        private const val EXTRA_BY_USER = "com.hiddify.app.BY_USER"

        /**
         * Stops the service. [byUser] false when the app stops it to connect again: the kill
         * switch then keeps all traffic blocked in between.
         */
        fun stop(byUser: Boolean = true) {
            revokePreTunSsoRequest()
            Application.application.sendBroadcast(
                    Intent(Action.SERVICE_CLOSE).setPackage(
                            Application.application.packageName
                    ).putExtra(EXTRA_BY_USER, byUser)
            )
        }


    }

    @Volatile var fileDescriptor: ParcelFileDescriptor? = null

    private val preTunLock = Any()
    @Volatile private var preTunSsoId: Int? = null
    private var preTunNetwork: android.net.Network? = null
    private var preTunDeadline: Long = 0L
    private val preTunNetworkWatch = Any()
    private var preTunCancelled = false
    private var preTunAnswerForwarded = false
    private var preTunSsoReady = false // main thread
    @Volatile private var stagedSession = false // not sticky, even after authentication
    private var preTunWatch: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun preTunSsoAllowed(): Boolean {
        val vpn = service as? VPNService
        return PreTunSso.allowed(
            vpn != null && Settings.serviceClass() == VPNService::class.java, GrpcClientProvider.usesMutualTls, KillSwitch.on,
            Settings.killSwitchBlocked || vpn?.blocking == true, vpn?.allowsPreTunSso() == true,
        )
    }

    private fun preTunNetworkUnchanged(): Boolean {
        val network = preTunNetwork ?: return false
        return DefaultNetworkMonitor.defaultNetwork == network &&
            Application.connectivity.getNetworkCapabilities(network)
                ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
    }

    private fun preTunBeforeDeadline() = android.os.SystemClock.elapsedRealtime() < preTunDeadline

    private fun preTunIsCurrentDefault() = preTunNetworkUnchanged() && Application.connectivity.activeNetwork == preTunNetwork

    internal fun establishTun(establish: () -> ParcelFileDescriptor, releaseBlock: () -> Unit): Int =
        synchronized(preTunLock) {
            val staged = stagedSession
            if (staged) {
                check(preTunSsoId != null && fileDescriptor == null && status.value == Status.Starting &&
                    PreTunSso.canOpenTun(preTunAnswerForwarded, preTunCancelled, preTunSsoAllowed()) &&
                    preTunBeforeDeadline() && preTunIsCurrentDefault()) {
                    "Android network or policy changed before VPN activation"
                }
            }
            val fd = establish()
            if (staged && (preTunCancelled || !preTunSsoAllowed() || !preTunBeforeDeadline() ||
                    !preTunIsCurrentDefault() || status.value != Status.Starting)) {
                fd.close()
                error("Staged VPN start was cancelled while installing the TUN")
            }
            // Keep a staged FD provisional. Only an explicit core activation acknowledgement commits it.
            fileDescriptor = fd
            if (!staged) releaseBlock()
            fd.fd
        }

    private fun commitOpenedTun(id: Int): Boolean {
        synchronized(preTunLock) {
            if (!PreTunSso.canCommit(preTunSsoId, id, fileDescriptor != null) || preTunCancelled ||
                !preTunSsoAllowed() || !preTunBeforeDeadline() || !preTunIsCurrentDefault() ||
                status.value != Status.Starting) return false
            clearPreTunSso()
            status.value = Status.Started
        }
        GlobalScope.launch(Dispatchers.IO) { DefaultNetworkListener.stop(preTunNetworkWatch) }
        notification.show(activeProfileName, R.string.status_started)
        GlobalScope.launch(Dispatchers.Main) {
            if (status.value == Status.Started && stagedSession) notification.start(mutualTls = true)
        }
        return true
    }

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)

    // The home screen widget follows the service, also while no app UI runs. It is registered in
    // onCreate, not here: BoxService is built in the service's constructor, before Android gives
    // the service its Context, and observeForever calls the observer at once.
    private val widgetObserver = Observer<Status> { HomeWidget.onServiceStatus(service, it) }

    // What the service is doing, kept by Android with the process: when Android ends the process,
    // the next run reads it back with how it ended (AppCrashRecorder), so an unclean exit of the
    // VPN says what the service was doing, and since when.
    private val stateObserver = Observer<Status> { recordState(it.name) }

    private fun recordState(state: String) {
        val kind = if (service is VPNService) "vpn" else "proxy"
        val blocking = if (service is VPNService && service.blocking) " blocking" else ""
        AppCrashRecorder.recordServiceState(service, "$kind $state$blocking since ${AppCrashRecorder.iso(System.currentTimeMillis())}")
    }
//    private var boxService: BoxService? = null
    private var receiverRegistered = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Action.SERVICE_CLOSE -> {
                    stopService(intent.getBooleanExtra(EXTRA_BY_USER, true))
                }

                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        // a receiver runs on the main thread, and waking the core is a call into it
                        GlobalScope.launch(Dispatchers.IO) { serviceUpdateIdleMode() }
                    }
                }
            }
        }
    }
    


    private var activeProfileName = ""

    /// Mode last passed to the core setup for the VPN gRPC server (2 mTLS / 4 insecure).
    private var grpcSetupMode: Int = 4

    /**
     * A start without the app: nothing else moves the core off a port another program holds. Only
     * before a new start: in a reload the port is held by this service's own core. The app, if it
     * runs, learns the port with the Started status (EventHandler).
     */
    private fun moveOffTakenPort() {
        val saved = Settings.grpcServiceModePort
        val port = CorePorts.pick(saved)
        if (port != saved) {
            Log.i(TAG, "port $saved is taken by another program; using $port")
            Settings.grpcServiceModePort = port
        }
        // always: the app can have written another port there while it was open and not connected, and
        // the widget's taps look for the core at the one in the file
        CorePorts.save(File(Settings.baseDir), port)
    }

    /** Why a start failed: the alert the app shows. */
    private class StartFailure(val alert: Alert, val message: String?)

    /**
     * Sets the core up and, when asked, starts it; null when it worked. It does not tear down on
     * failure: the caller does (teardown), so a stop and a failed start share one teardown. A stop
     * cancels it, and it checks for that after each call into the core, so a stop during Starting
     * no longer gets Started, a started core and a polling notification after it.
     */
    private suspend fun startService(startCore: Boolean): StartFailure? {
        try {
            // Starting is set by who started this (onStartCommand, a reload), on the main thread:
            // posted from here it could land after a stop's Stopping
            Log.d(TAG, "starting service")
            withContext(Dispatchers.Main) {
                notification.show(activeProfileName, R.string.status_starting)
            }

            val selectedConfigPath = Settings.activeConfigPath
            if (selectedConfigPath.isBlank()) {
                return StartFailure(Alert.EmptyConfiguration, null)
            }

            activeProfileName = Settings.activeProfileName

            withContext(Dispatchers.Main) {
                notification.show(activeProfileName, R.string.status_starting)
                binder.broadcast {
                    it.onServiceResetLogs(listOf())
                }
            }

            DefaultNetworkMonitor.start()
            if (preTunSsoId != null) {
                val network = Application.connectivity.activeNetwork
                if (network == null || Application.connectivity.getNetworkCapabilities(network)
                        ?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN) != true) {
                    return StartFailure(Alert.StartService, "No underlying network for FortiGate sign-in")
                }
                synchronized(preTunLock) { preTunNetwork = network }
                DefaultNetworkListener.start(preTunNetworkWatch) { current ->
                    val changed = synchronized(preTunLock) {
                        if (preTunSsoId == null || current == preTunNetwork) false
                        else { preTunCancelled = true; true }
                    }
                    if (changed) GlobalScope.launch(Dispatchers.Main) { stopService(byUser = false) }
                }
            }
            CombinedNetworks.start()
            activePlatformInterface = platformInterface
            // 2 = GRPC_BACKGROUND (mTLS), 4 = GRPC_BACKGROUND_INSECURE. Must match the core close.
            grpcSetupMode = if (GrpcClientProvider.usesMutualTls) 2 else 4
            try {
                setupWithPlatform(
                    coreSetupOptions(grpcSetupMode, "127.0.0.1:${Settings.grpcServiceModePort}"),
                    platformInterface,
                )
                // the core trusts the client certificate stored in the base folder by itself
                // the widget's background engine (WidgetTapWorker) can not ask this core for the
                // server certificate: it reads it beside the client identity. Only this core's:
                // without it the widget sends its taps to the app (HomeWidget.coreReachable)
                runCatching {
                    val serverCert = File(File(Settings.baseDir, "grpc"), "server.pem")
                    serverCert.delete()
                    if (grpcSetupMode == 2) serverCert.writeBytes(getServerPublicKey())
                }.onFailure { Log.w(TAG, "server certificate not written", it) }
                setCoreStoppedListener(coreStoppedListener)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "core setup failed", e)
                return StartFailure(Alert.CreateService, e.message ?: e.toString())
            }
            coroutineContext.ensureActive()

            if (startCore) {
                sendStartOptions()?.let { return StartFailure(Alert.StartService, it) }
                coroutineContext.ensureActive()
                coreStart("", "")
                coroutineContext.ensureActive()
            }
            withContext(Dispatchers.Main) {
                // on the main thread, where a stop sets Stopping and cancels this start: either
                // the stop came first and this start ends here, or Started comes before Stopping
                coroutineContext.ensureActive()
                if (preTunSsoId != null) {
                    preTunSsoReady = true
                } else {
                    status.value = Status.Started
                    notification.show(activeProfileName, R.string.status_started)
                }
            }
            if (preTunSsoId == null) notification.start(mutualTls = grpcSetupMode == 2)
            return null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // a stop had the core give this start up (cancelStart): the stop tears down
            coroutineContext.ensureActive()
            return StartFailure(Alert.StartService, e.message)
        }
    }

    /**
     * Sends the core the app's options as they are now, which the app keeps in
     * [START_OPTIONS_FILE] (home_widget_sync, home_widget_background), before it starts the
     * active profile without the app. Without them the core starts with the options it was last
     * sent, from before a setting changed while it was stopped. Whether there is a TUN is this
     * service's own: the file may still be on its way when the mode just changed ([move]), and
     * a proxy service can not open a TUN. Says why it failed.
     * TODO(core): once the core keeps the app's settings itself, this file goes.
     */
    private fun sendStartOptions(): String? {
        val file = File(Settings.baseDir, START_OPTIONS_FILE).takeIf { it.isFile } ?: return null
        return try {
            val options = org.json.JSONObject(file.readText()).put("enable-tun", service is VPNService)
            // GrpcCoreClient made directly, never GrpcClient.create(CoreClient::class): that finds
            // the class by name with reflection, which a release build's R8 renaming broke, so
            // every start without the app (tile, widget, always-on, boot) failed (see
            // ServiceNotification, hiddify-app#2949). proguard-rules.pro keeps the classes too.
            val client = GrpcCoreClient(GrpcClientProvider.grpcClient(grpcSetupMode == 2))
            val reply = client.ChangeHiddifySettings()
                .executeBlocking(ChangeHiddifySettingsRequest(hiddify_settings_json = options.toString()))
            if (reply.message_type == MessageType.EMPTY) null else "${reply.message_type} ${reply.message}"
        } catch (e: Exception) {
            Log.e(TAG, "the app's options were not sent", e)
            e.message ?: e.toString()
        }
    }

    fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    /** Whether the running start started the core itself: a reload does the same. */
    private var startedCore = false

    suspend fun serviceReload0() {
        if (preTunSsoId != null) return
        notification.close()
        status.postValue(Status.Starting)
        // the kill switch: nothing goes out around the tunnel while the core starts again
        if (KillSwitch.on && service is VPNService) service.blockAll()

        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        
//        boxService?.apply {
//            runCatching {
//                close()
//            }.onFailure {
//                writeLog("service: error when closing: $it")
//            }
//            Seq.destroyRef(refnum)
//        }
        coreStop()
//        boxService = null
        startService(startedCore)?.let { teardown(it) }
    }

    fun setSystemProxyEnabled(isEnabled: Boolean) {
        serviceReload()
    }

    // Synchronized: each change runs in its own IO coroutine, and a Doze that ends right after it
    // starts must not have its pause run after its wake (the core would stay paused); reading the
    // mode and acting on it under one lock makes the last call follow the current mode.
    @RequiresApi(Build.VERSION_CODES.M)
    @Synchronized
    private fun serviceUpdateIdleMode() {
        // Doze: the core closes its idle connections and pauses its timers until Doze ends
        if (Application.powerManager.isDeviceIdleMode) {
            corePause()
        } else {
            coreWake()
        }
    }

    /**
     * Told by the core when it stops by itself (a start, stop or reload that failed), on a thread
     * of the core's. Only the app saw that, on the core's status stream: with the app closed (a
     * start by always-on, the tile, the shortcut, or the app gone since), the service stayed up,
     * with its TUN and nothing behind it.
     */
    private val coreStoppedListener = object : CoreStoppedListener {
        override fun onCoreStopped(messageType: Int, message: String) {
            GlobalScope.launch(Dispatchers.Main) { coreStopped(message) }
        }
    }

    /** The core stopped by itself: the service goes down with it, and tells why. Main thread. */
    private fun coreStopped(message: String?) {
        // a start still running reports its own failure; a stop under way is already going down
        if (status.value != Status.Started && !(preTunSsoReady && status.value == Status.Starting)) return
        Log.w(TAG, "the core stopped by itself: $message")
        status.value = Status.Stopping
        notification.stopping()
        GlobalScope.launch(Dispatchers.IO) { teardown(StartFailure(Alert.StartService, message)) }
    }

    /** The start in progress; a stop cancels it and waits for it before it tears down. */
    private var startJob: Job? = null

    /** The user stopped while a teardown that keeps the kill switch's block ran. Main thread. */
    private var userStopped = false

    private fun stopService(byUser: Boolean = true) {
        // a stop while the kill switch blocks: the user lets the traffic out
        if (status.value == Status.Stopped) {
            if (byUser) releaseBlock()
            return
        }
        if (status.value == Status.Stopping) {
            if (byUser) {
                userStopped = true
                // written now too: the stop under way is the app's own, which leaves it to teardown
                GlobalScope.launch(Dispatchers.IO) { Settings.startedByUser = false }
            }
            return
        }
        status.value = Status.Stopping
        notification.stopping()
        val start = startJob
        val pendingSso = synchronized(preTunLock) {
            if (preTunSsoId != null) preTunCancelled = true
            preTunSsoId != null
        }
        GlobalScope.launch(Dispatchers.IO) {
            // Before anything that takes time: if Android ends the process during the stop, its
            // restart of the service must not connect again (Settings.startedByUser). A stop of the
            // app's own leaves it to teardown, which first says whether the kill switch blocks.
            if (byUser) Settings.startedByUser = false
            // A start still calling into the core finishes that call first: closing the core
            // under it raced its setup. Cancelling the job does not reach into the core, so the
            // core is asked to give the start up; without it, a start that hung kept this stop
            // and every start after it waiting until the app was killed (hiddify-app#2688).
            // The job first: the start sees the stop, not a failure, when the core gives it up.
            if (start != null) {
                start.cancel()
                if (pendingSso || !start.isCompleted) {
                    runCatching { coreCancelStart() }.onFailure { Log.e(TAG, "cancelling the start", it) }
                }
                start.join()
            }
            teardown(null, keepBlock = !byUser)
        }
    }

    /**
     * Takes everything down: the receiver, the TUN, the core and its gRPC servers, the network
     * monitor, the notification and, with it, the foreground, and the service. A stop and a failed
     * start both end here; a failed start used to only set Stopped, leaving the core, the TUN and
     * the service up. Running it twice is harmless. [keepBlock]: the app stops to connect again.
     */
    private suspend fun teardown(failure: StartFailure?, keepBlock: Boolean = false) = withContext(NonCancellable) {
        synchronized(preTunLock) {
            if (preTunSsoId != null) preTunCancelled = true
        }
        // The kill switch: the core went down without the user stopping it (a crash, a failed
        // start or reload, a reconnect), so a TUN that drops everything takes the core's place, before the
        // core's goes down, and stays until the core is back or the user stops.
        val block = service is VPNService && ((stagedSession && service.blocking) ||
            ((failure != null || keepBlock) && KillSwitch.on && service.blockAll()))
        // Kept apart from startedByUser, which the app also clears on a failure: Android's
        // restart of the service, after it ends the process, puts the block up again.
        Settings.killSwitchBlocked = block
        Settings.startedByUser = false
        withContext(Dispatchers.Main) {
            // still listening while blocked: the user's stop must reach the service
            if (receiverRegistered && !block) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.stopping()
        }
        synchronized(preTunLock) {
            fileDescriptor?.close()
            fileDescriptor = null
        }
        if (!block && service is VPNService) service.releaseBlock()
        if (activePlatformInterface === platformInterface) activePlatformInterface = null
        clearCoreStoppedListener() // its own close is not a stop to report
        // Close the mode we actually started. Old code always closed 4 (insecure), so
        // mTLS background (mode 2) left :17079 listening and reconnect failed with
        // "background service did not stop".
        // Closing stops the core, which can take seconds: never on the main thread, or the
        // app freezes while it disconnects.
        val closeStart = System.currentTimeMillis()
        for (mode in linkedSetOf(grpcSetupMode, 2, 4)) {
            runCatching { coreClose(mode) }.onFailure { Log.e(TAG, "closing the core ($mode)", it) }
        }
        Log.i(TAG, "core closed in ${System.currentTimeMillis() - closeStart}ms")
        // after the core: until it is closed it may still ask for the default network
        CombinedNetworks.stop()
        DefaultNetworkListener.stop(preTunNetworkWatch)
        DefaultNetworkMonitor.stop()
        withContext(Dispatchers.Main) {
            if (failure != null) {
                binder.broadcast { callback ->
                    callback.onServiceAlert(failure.alert.ordinal, failure.message)
                }
            }
            status.value = Status.Stopped
            clearPreTunSso()
            stagedSession = false
            if (current === this@BoxService) current = null
            modeWatch?.let { Settings.unwatch(it) }
            modeWatch = null
            notification.close()
            if (block && userStopped) {
                releaseBlock()
            } else if (block) {
                // in the foreground, saying so, for as long as it blocks
                notification.show(activeProfileName, R.string.status_blocked, blocked = true)
                watchKillSwitch()
            } else {
                service.stopSelf()
            }
        }
    }

    /** A change of the service mode moves the connection ([move]). */
    private var modeWatch: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    /** Turning the kill switch off lets the traffic out of a block. */
    private var killSwitchWatch: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun watchKillSwitch() {
        if (killSwitchWatch != null) return
        killSwitchWatch = Settings.watchKillSwitchOff {
            if (status.value == Status.Stopped) releaseBlock()
        }
    }

    /** Ends a block of the kill switch: the TUN, the notification and the service go. Main thread. */
    private fun releaseBlock() {
        Settings.killSwitchBlocked = false
        killSwitchWatch?.let { Settings.unwatch(it) }
        killSwitchWatch = null
        if (service !is VPNService || !service.blocking) return
        service.releaseBlock()
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        notification.close()
        service.stopSelf()
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("SameReturnValue")
    internal fun onStartCommand(intent: Intent?): Int {
        // Tile/widget/system or duplicate requests are not allowed to make a pending stage sticky.
        if (stagedSession) {
            if (preTunSsoId != null && intent?.action == android.net.VpnService.SERVICE_INTERFACE) {
                stopService(byUser = false)
            }
            return PreTunSso.startMode(staged = true)
        }
        val stagedId = intent?.getIntExtra(EXTRA_PRE_TUN_SSO, 0)?.takeIf { it > 0 }
        if (stagedId != null) {
            val authorized = requestedPreTunSso == stagedId
            if (authorized) requestedPreTunSso = null
            if (!authorized || current != null || status.value != Status.Stopped ||
                intent?.getBooleanExtra(EXTRA_START_CORE, true) != false || !preTunSsoAllowed()) {
                // An existing connection or block is not this request's to touch.
                if (status.value == Status.Stopped && (service as? VPNService)?.blocking != true) {
                    notification.show(activeProfileName, R.string.status_starting)
                    binder.broadcast { it.onServiceAlert(Alert.StartService.ordinal, "Android policy prevents staged VPN start") }
                    notification.close()
                    service.stopSelf()
                }
                return PreTunSso.startMode(staged = current == null)
            }
            synchronized(preTunLock) {
                preTunSsoId = stagedId
                // Shorter than the app-side wait: a delayed Dart acknowledgement cannot commit an expired attempt.
                preTunDeadline = android.os.SystemClock.elapsedRealtime() + 4 * 60_000L
            }
            stagedSession = true
            Settings.startedByUser = false
            preTunWatch = Settings.watchWidgetTap {
                if (preTunSsoId != null && !preTunSsoAllowed()) stopService(byUser = false)
            }
        }
        // No intent: Android started the sticky service again after it ended the process (see
        // StartCommand). The user stopped it meanwhile: run nothing. Not a foreground start,
        // so it can end without startForeground. A block of the kill switch comes back instead.
        if (StartCommand.restoresBlock(intent == null, Settings.startedByUser, Settings.killSwitchBlocked, KillSwitch.on)) {
            return restoreBlock()
        }
        if (StartCommand.isUnwantedRestart(intent == null, Settings.startedByUser)) {
            Log.i(TAG, "restarted by Android after a stop: not starting")
            Settings.killSwitchBlocked = false
            service.stopSelf()
            return StartCommand.NOT_RUNNING
        }
        // Android's restart after the process crashed, natively (the core) or not: the same start
        // would crash again, in the background, and be restarted again. The VPN stays stopped,
        // as after any failed start; the crash is recorded and offered when the app opens.
        if (StartCommand.isRestartAfterCrash(intent == null, AppCrashRecorder.lastExitReason(service))) {
            return stopAfterCrash()
        }
        if (intent == null) Log.i(TAG, "restarted by Android after it ended the process")
        val startCore = intent?.getBooleanExtra(EXTRA_START_CORE, true) ?: true
        // Already up, and in the foreground: ignore duplicate start intents. Still sticky: the
        // last answer is the one Android keeps.
        if (status.value == Status.Started) {
            return StartCommand.forStart(Status.Started)
        }
        // Every start comes through startForegroundService, and Android kills the app ("did not
        // then call Service.startForeground()") when the service stops, or 10 seconds pass,
        // before startForeground is called. So go to the foreground here, on the main thread,
        // before anything slow (loading the core at boot) and before the returns below: a start
        // that arrives while a stop is still closing the core used to return without it, and
        // the stop's stopSelf() then crashed the app.
        try {
            notification.show(activeProfileName, R.string.status_starting)
        } catch (e: Exception) {
            Log.e(TAG, "cannot go to the foreground", e)
        }
        if (status.value == Status.Starting) {
            return StartCommand.forStart(Status.Starting)
        }
        // [move]: the old service goes down first, then this one starts as any start
        val moving = intent?.takeIf { it.getBooleanExtra(EXTRA_MOVE, false) }
        val old = current?.takeIf { it !== this }
        if (moving != null && old != null) {
            old.stopService()
            GlobalScope.launch(Dispatchers.Main) {
                var i = 0
                while (current === old && i < 50) {
                    delay(200)
                    i++
                }
                if (current == null) onStartCommand(Intent(moving).apply { removeExtra(EXTRA_MOVE) })
                else service.stopSelf()
            }
            return StartCommand.forStart(Status.Stopping)
        }
        // A stop is still tearing down the core/VPN; wait then start so reconnect
        // after disconnect does not hit CreateService from a raced core setup. Sticky like any
        // start: the VPN this brings up must come back if Android ends the process.
        if (status.value == Status.Stopping) {
            GlobalScope.launch(Dispatchers.IO) {
                var i = 0
                while (status.value == Status.Stopping && i < 50) {
                    delay(200)
                    i++
                }
                if (status.value == Status.Stopped) start(startCore)
            }
            return StartCommand.forStart(Status.Stopping)
        }
        status.value = Status.Starting
        userStopped = false
        // A normal start takes the block over. A staged attempt may never clear it.
        if (stagedId == null) Settings.killSwitchBlocked = false
        current = this
        if (modeWatch == null) modeWatch = Settings.watchServiceMode { move() }

        registerReceiver()

        // a new start watches nothing: the block, if any, stays until the core's TUN replaces it
        killSwitchWatch?.let { Settings.unwatch(it) }
        killSwitchWatch = null
        startJob = GlobalScope.launch(Dispatchers.IO) {
            if (stagedId == null) {
                Settings.startedByUser = true
                // the kill switch: nothing goes out around the tunnel while the core starts
                if (KillSwitch.on && service is VPNService) service.blockAll()
            } else if (!preTunSsoAllowed()) {
                teardown(StartFailure(Alert.StartService, "Android policy prevents staged VPN start"))
                return@launch
            }
            initialize()
            startedCore = startCore
            if (startCore) moveOffTakenPort()
            startService(startCore)?.let { teardown(it) }
        }
        return PreTunSso.startMode(staged = stagedId != null)
    }

    private fun clearPreTunSso() {
        preTunWatch?.let { Settings.unwatch(it) }
        preTunWatch = null
        preTunSsoReady = false
        synchronized(preTunLock) {
            preTunSsoId = null
            preTunNetwork = null
            preTunDeadline = 0L
            preTunCancelled = false
            preTunAnswerForwarded = false
        }
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        ContextCompat.registerReceiver(service, receiver, IntentFilter().apply {
            addAction(Action.SERVICE_CLOSE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            }
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    /**
     * Android started the service again after it ended the process while the kill switch blocked
     * all traffic: the block comes back as teardown left it, in the foreground, until the user
     * stops, turns the kill switch off, or connects again. Main thread.
     */
    private fun restoreBlock(): Int {
        Log.i(TAG, "restarted by Android while the kill switch blocked: blocking again")
        try {
            notification.show(activeProfileName, R.string.status_blocked, blocked = true)
        } catch (e: Exception) {
            Log.e(TAG, "cannot go to the foreground", e)
        }
        if (service !is VPNService || !service.blockAll()) {
            Log.w(TAG, "the kill switch could not block again")
            Settings.killSwitchBlocked = false
            notification.close()
            service.stopSelf()
            return StartCommand.NOT_RUNNING
        }
        registerReceiver()
        watchKillSwitch()
        return StartCommand.RUNNING
    }

    /**
     * Android started the sticky service again after the process crashed while it ran
     * ([StartCommand.isRestartAfterCrash]): the core is not started again. The VPN ends as a
     * failed start does in [teardown]: the user's connection is over (startedByUser), and with
     * the kill switch on the traffic stays blocked until the user stops or connects again, since
     * the core went down without a stop. Main thread.
     */
    private fun stopAfterCrash(): Int {
        Log.w(TAG, "restarted by Android after the process crashed: not starting the core again")
        val block = KillSwitch.on && service is VPNService
        // first: the next line writes both to the disk, and one without the other would let the traffic out
        // after another restart
        Settings.killSwitchBlocked = block
        Settings.startedByUser = false
        if (block) return restoreBlock()
        service.stopSelf()
        return StartCommand.NOT_RUNNING
    }

    fun onBind(intent: Intent): IBinder {
        return binder
    }

    /** From the service's onCreate, once its Context is attached. */
    fun onCreate() {
        status.observeForever(widgetObserver)
        status.observeForever(stateObserver)
    }

    fun onDestroy() {
        if (preTunSsoId != null && status.value == Status.Starting) stopService(byUser = false)
        status.removeObserver(widgetObserver)
        status.removeObserver(stateObserver)
        // Android can destroy the service without a stop: a later end of the process says so
        recordState("destroyed in ${status.value?.name}")
        if (activePlatformInterface === platformInterface) activePlatformInterface = null
        binder.close()
    }

    fun onRevoke() {
        stopService()
    }

    internal fun sendNotification(notification: Notification) {
        return
        val builder =
            NotificationCompat.Builder(service, notification.identifier).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_launcher_foreground)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (!notification.subtitle.isNullOrBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (!notification.openURL.isNullOrBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.SERVICE).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        notification.identifier,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.identifier, notification.typeID, builder.build())
        }
    }

    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            Application.notification.cancel(identifier, typeID)
        }
    }

     fun writeDebugMessage(message: String?) {
        Log.d("BoxService", message!!)
        binder.broadcast {
            it.onServiceWriteLog(message)
        }
    }

}
