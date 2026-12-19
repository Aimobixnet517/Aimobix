# Aimobix Privacy Policy

Last updated: 2026-12-15

Aimobix (`io.aimobix.vpn`) is an open-source Android VPN client designed with a strictly minimal permission surface and zero tracking.

## What Aimobix does NOT do
- Does **not** collect, sell, or share personal information, browsing history, DNS queries, or contacts.
- Does **not** bundle advertising, analytics, or crash-reporting SDKs.
- Does **not** request `QUERY_ALL_PACKAGES`, `READ_SMS`, `BIND_ACCESSIBILITY_SERVICE`, `BIND_NOTIFICATION_LISTENER_SERVICE`, or `REQUEST_INSTALL_PACKAGES`.
- Disables Android cloud backups (`allowBackup="false"`) and cleartext HTTP traffic (`usesCleartextTraffic="false"`).

## Local device data
- **Preferences:** Your selected language, connection method, Split Tunnel app exclusions, DNS selection, and AdBlock toggle are stored solely on-device in private `SharedPreferences`.
- **Diagnostic logs:** Connection events and optional core logs are kept locally in `filesDir` and only leave your device if you manually tap **Copy** and share them yourself.
- **Installed apps list:** Aimobix queries only launchable apps via `<queries>` (`ACTION_MAIN` / `CATEGORY_LAUNCHER`) strictly on-device to power the user-controlled Split Tunnel selector.

## Network connections
- **VPN traffic:** When connected, traffic is routed through the selected engine (currently Lantern / Radiance).
- **Public IP check:** Optional lookup displaying your current public IP and country code.
- **AdBlock lists (opt-in):** When **Block ads** is enabled, Aimobix downloads public open-source domain blocklists over HTTPS every 15 minutes (AdAway, StevenBlack, Peter Lowe, HaGeZi Light, OISD/1Hosts Lite) directly into private app storage.
- **Custom DNS (opt-in):** When you choose DoT, DoH, IPv4, or IPv6 DNS instead of `Auto`, DNS lookups go strictly to the resolver you selected or entered.

## Signing & verification
Official releases are built reproducibly via GitHub Actions with `v1+v2+v3` APK signatures and published alongside `SHA256SUMS.txt`.
