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
- **Usage in Aimobix:** Referenced to study Tor transport fallback and exit-country selection (independently
  implemented in Aimobix) and Lantern 10+ Android connection lifecycle patterns
  (cached config behavior, network monitoring, and smart routing concepts). The public
  `openvpn-server-ca.crt` and Germany profile at commit
  [`87961aa31fc6e34c0e7a1ab6d88d350856e9b946`](https://github.com/mlmvpn/mlmvpn_android/tree/87961aa31fc6e34c0e7a1ab6d88d350856e9b946/app/src/main/assets/openvpn)
  corroborate the same McAfee CA those profiles rely on; TLS peer/hostname checks remain
  enabled. This is a third-party profile mirror, not an official CA publication. Aimobix
  implements its own
  original Kotlin/Compose UI and engine adapter layer without copying MLM VPN's interface.

## 3. arman-vpn client (`armanlife/arman-vpn-client`)
- **URL:** https://github.com/armanlife/arman-vpn-client
- **License:** GNU General Public License v3.0 (GPLv3)
- **Usage in Aimobix:** The Mozilla VPN method binds the upstream Go core
  (`core/mobile`, pinned at `d42be7573ae36d512dd178b54b61304174a53c3e`) with `gomobile` into
  `app/libs/core.aar` during CI, exactly as the upstream's own build does. Only the connection
  engine APIs are consumed — the Aimobix UI (Kotlin/Compose), service wiring, method settings,
  and server-list presentation are original and copy no upstream interface designs. Combined
  distribution remains GPLv3-compatible (see licensing note below).

## 4. hev-socks5-tunnel
- **URL:** https://github.com/heiher/hev-socks5-tunnel (vendored via arman-vpn-client at the pinned commit)
- **License:** MIT (Copyright (c) 2022 hev)
- **Usage in Aimobix:** Built as the `:hev-socks5-tunnel` ndk-build module; the library reads the
  VPN's TUN file descriptor and carries TCP/UDP flows to the Mozilla core's SOCKS5 endpoint.
  The Kotlin JNI bridge (`Tun2Socks.kt`) is a thin binding to the upstream native API.
- **Aimobix change:** `socks5.udp: 'reject'` answers UDP with ICMP port unreachable (used with Tor, which carries no UDP).

## 4b. Bouncy Castle (`org.bouncycastle:bcprov-jdk18on`, `bcpkix-jdk18on`)
- **URL:** https://www.bouncycastle.org/
- **License:** Bouncy Castle Licence (MIT-style, attribution-only)
- **Usage in Aimobix:** Generates the app's local certificate authority ("Aimobix Relay CA")
  and the per-host leaf certificates the Google Script relay's loopback TLS proxy serves.
  All key material is created on-device and never leaves it.

## 5. Licensing Note for Releases
Because `liblantern.aar` (built from `getlantern/lantern`) is licensed under GPLv3, any combined APK
distributed with `liblantern.aar` bundled must comply with GPLv3 source-availability obligations and
retain attribution notices for both **Aimobix** (`NOTICE`) and upstream components listed above.

## 6. Orbot built-in bridge defaults
- **Source:** https://github.com/guardianproject/orbot/tree/dac05c7ec9f8ac93be12f675e0f4966b42059dc7/app/src/main/assets/builtin-bridges.json
- **Copyright:** Copyright (c) 2009–2026 Nathan Freitas, The Guardian Project.
- **License:** 3-clause BSD; see https://github.com/guardianproject/orbot/blob/master/LICENSE for the full license terms.
- **Usage:** An offline snapshot of public default bridge addresses, not a guarantee of reachability.

Copyright (c) 2009-2026, Nathan Freitas, The Guardian Project

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

* Redistributions of source code must retain the above copyright notice,
  this list of conditions and the following disclaimer.
* Redistributions in binary form must reproduce the above copyright notice,
  this list of conditions and the following disclaimer in the documentation
  and/or other materials provided with the distribution.
* Neither the names of the copyright owners nor the names of its contributors
  may be used to endorse or promote products derived from this software without
  specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

## Community bridge list snapshot
- **Sources:** https://github.com/center2055/OnionHop-Bridges-Collector and https://github.com/scriptzteam/Tor-Bridges-Collector-v2
- **Usage:** `app/src/main/assets/tor/snapshot-bridges.json` is a snapshot of their public obfs4 and WebTunnel lists, taken 2026-12-22. It is untrusted data, parsed as bridge lines only, and no guarantee of reachability.

## ByeDPI

https://github.com/hufrea/byedpi (commit 97bdf6b4735ae0d004bed76aee4af0372cd55ab7), built by `scripts/prepare-tor-engine.sh` as `libciadpi.so` and run as a local proxy for the SNI setting.

```
MIT License

Copyright (c) 2024 hufrea

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## Orbot DNS server list

`app/src/main/assets/tor/dns-ir.txt` holds the addresses from `dns-ir.json` in
https://github.com/guardianproject/orbot-android under the BSD 3-Clause license:

```
Copyright (c) 2009-2026, Nathan Freitas, The Guardian Project

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

    * Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

    * Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.

    * Neither the names of the copyright owners nor the names of its
contributors may be used to endorse or promote products derived from
this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND
CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES,
INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR
CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION)
HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR
OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

## Psiphon Tunnel Core v2.0.44
Psiphon Inc., GPL v3 or later. [Source and license](https://github.com/Psiphon-Labs/psiphon-tunnel-core/tree/v2.0.44).
The Android library's gomobile namespace and JNI library are relocated by
scripts/shade-iptproxy-aar.py. Public server-list verification keys, public list
locations and generic test identifiers follow [MLMVPN](https://github.com/mlmvpn/mlmvpn_android).
For distribution obtain assigned identifiers from Psiphon and satisfy GPL
source distribution requirements for the combined binary.

Psiphon bootstrap data (app/src/main/assets/server_entries.txt) from https://github.com/mlmvpn/mlmvpn_android at fa64b25dd61237a3f6738f1494deb20cf756eee7. See upstream GPLv3 license in docs/mlmvpn-LICENSE.
