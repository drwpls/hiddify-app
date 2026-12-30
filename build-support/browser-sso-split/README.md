# FortiGate split routing in the regular Android SSO build

This build uses normal Android VPN startup. It does not include the pre-TUN test changes or change TLS verification. The GitHub Actions job builds Hiddify Core at `9ef0b0b8653acc586de0b52ff0769b782b76490c` with the split-routing patch in this directory.

On an ordinary Android profile with both VLESS and FortiGate, the main proxy and its remote DNS do not use FortiGate. The work VPN appears in its own status group, so it can still prompt for sign-in. An explicit proxy filter that matches only FortiGate can route work traffic through it; if a broader filter also matches personal proxies, it keeps only those personal matches. Name-based work-only rules use the DNS advertised by FortiGate, not the public remote DNS. Do not include the login page or public identity provider in work-only rules. The app does not invent internal routes. Single-server profiles and intentional gateway detours retain their previous behavior.

To verify on Android, connect to the mixed profile and open a public site while FortiGate is waiting for sign-in. Then open a work destination matching the FortiGate rule and complete sign-in. Confirm that public traffic still uses the main proxy and that the work connection uses FortiGate. Gateway certificate trust is a separate requirement.
