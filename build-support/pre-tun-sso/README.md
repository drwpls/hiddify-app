# Android FortiGate pre-TUN prototype

The `android-pre-tun-sso` branch is for on-device testing, not the signed release. CI builds the core from Hiddify Core commit `9ef0b0b8653acc586de0b52ff0769b782b76490c` (including its pinned submodules) with the patches in this directory. The test APK has the separate package `com.drwpls.hiddify.sso.pretun` and is signed with a disposable Android debug key. The existing Hiddify SSO release and its signing key are not used.

The intended order is: start the core without installing Android VPN routes, sign in to FortiGate using the default browser, then install Android's VPN routes using the same authenticated FortiGate connection. Before the routes are installed, phone traffic uses the underlying network. The test app's Home Connect requires an eligible FortiGate SSO configuration; it does not fall back to the normal TUN-first path. Do not use the prototype to evade an always-on VPN, Android lockdown, a Hiddify kill switch, or your organization's network policy.

## On-device acceptance checks

1. Import a test copy of the FortiGate/VLESS profile into **Hiddify SSO Test**. Keep a separate copy of your working configuration. Select VLESS for ordinary traffic. Close old FortiGate sign-in tabs before testing the first successful attempt.
2. With the Android VPN inactive, tap Connect. The browser must open while Android has no active VPN for this app. Verify that it can reach the gateway and the identity provider.
3. Finish the sign-in. Confirm the VPN becomes active only after the FortiGate connection is up, with no second sign-in. Check a work destination and a public one.
4. Repeat with cancellation, app process death before the callback, a network switch and an old sign-in tab. None should activate the VPN for an abandoned attempt. Then test another profile and ensure its existing startup is unchanged.
5. Use only authorized test accounts. When sharing debug logs, remove the SSO callback and query string, cookies, passwords and your personal proxy configuration. Do not publish a signed update based on build success alone.

The initial full Flutter run on this branch passed 1,615 tests and failed five crash-report dialog tests at provider disposal. The test APK job runs static analysis and the connection, core, and sign-in suites; it is not a substitute for a clean full release build.
