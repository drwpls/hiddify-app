package com.hiddify.hiddify.bg

/** A foreground-only start, separate from the service's ordinary sticky start. */
internal object PreTunSso {
    // Android didn't expose both VPN policy queries before API 29. Fail closed there.
    fun allowed(vpn: Boolean, mutualTls: Boolean, killSwitch: Boolean, blocked: Boolean, policyClear: Boolean) =
        vpn && mutualTls && !killSwitch && !blocked && policyClear

    fun startMode(staged: Boolean) = if (staged) StartCommand.NOT_RUNNING else StartCommand.RUNNING

    fun canCancel(pendingId: Int?, requestedId: Int, alreadyCancelled: Boolean) =
        pendingId == requestedId && !alreadyCancelled

    fun canOpenTun(answerForwarded: Boolean, cancelled: Boolean, policyClear: Boolean) =
        answerForwarded && !cancelled && policyClear

    fun canCommit(pendingId: Int?, requestedId: Int, tunInstalled: Boolean) =
        pendingId == requestedId && tunInstalled
}
