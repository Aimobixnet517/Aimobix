# Third-Party Notices & Attribution

Aimobix retains its own `NOTICE` file as the original project credit. When building and distributing
Aimobix with the bundled native Lantern core (`liblantern.aar`), the following upstream projects and
licenses apply:

## 1. Lantern (`getlantern/lantern`)
- **URL:** https://github.com/getlantern/lantern
- **License:** GNU General Public License v3.0 (GPLv3)
- **Usage in Aimobix:** Aimobix's `scripts/build-lantern-aar.sh` compiles the official upstream
  `lantern-core/mobile`, `lantern-core/utils`, and `sing-box/experimental/libbox` packages via
  `gomobile` into `app/libs/liblantern.aar`. Only the connection engine APIs are used — no UI assets
  or interface designs are copied.

## 2. MLM VPN Android (`mlmvpn/mlmvpn_android`)
- **URL:** https://github.com/mlmvpn/mlmvpn_android
- **Author:** mlmvpn
- **License:** GNU General Public License v3.0 (GPLv3) with additional attribution term
- **Usage in Aimobix:** Referenced to study Lantern 10+ Android connection lifecycle patterns
  (cached config behavior, network monitoring, and smart routing concepts). The public
  `openvpn-server-ca.crt` and Germany profile at commit
  [`87961aa31fc6e34c0e7a1ab6d88d350856e9b946`](https://github.com/mlmvpn/mlmvpn_android/tree/87961aa31fc6e34c0e7a1ab6d88d350856e9b946/app/src/main/assets/openvpn)
  also corroborate the McAfee CA for the same `de.lazerpenguin.com` endpoint. Aimobix's pinned
  copy is used only to migrate profiles containing one known expired CA; TLS peer/hostname checks
  remain enabled. This is a third-party profile mirror, not an official TunnelBear CA publication,
  and the CA has not been verified against a live TunnelBear server. Aimobix implements its own
  original Kotlin/Compose UI and engine adapter layer without copying MLM VPN's interface.

## 3. Licensing Note for Releases
Because `liblantern.aar` (built from `getlantern/lantern`) is licensed under GPLv3, any combined APK
distributed with `liblantern.aar` bundled must comply with GPLv3 source-availability obligations and
retain attribution notices for both **Aimobix** (`NOTICE`) and upstream components listed above.
