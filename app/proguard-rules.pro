# Match getlantern/lantern release safety so gomobile / Go / JNI reverse callbacks never break.
-dontobfuscate
-keepattributes Signature,Exceptions,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Keep gomobile / Lantern Radiance / sing-box JNI bindings and callback interfaces intact.
-keep class lantern.io.** { *; }
-keep interface lantern.io.** { *; }
-keep class go.** { *; }
-keep interface go.** { *; }

# Keep all Aimobix engine/bridge classes implementing Go/gomobile interfaces.
-keep class io.aimobix.vpn.engine.** { *; }
-keep class * implements lantern.io.utils.PlatformInterface { *; }
-keep class * implements lantern.io.utils.FlutterEventEmitter { *; }
-keep class * implements lantern.io.libbox.LocalDNSTransport { *; }
-keep class * implements lantern.io.libbox.NetworkInterfaceIterator { *; }
-keep class * implements lantern.io.libbox.StringIterator { *; }

# Keep official WireGuard GoBackend tunnel library intact.
-keep class com.wireguard.** { *; }
-keep class net.i2p.crypto.eddsa.** { *; }
-dontwarn sun.security.x509.X509Key
-keep interface com.wireguard.** { *; }

# Keep VPN service, Quick Settings tile, and WorkManager entry points.
-keep class io.aimobix.vpn.service.AimobixVpnService { *; }
-keep class io.aimobix.vpn.service.ProtonTunnelService { *; }
-keep class io.aimobix.vpn.engine.proton.ProtonStealthRelay { *; }
-keep class io.aimobix.vpn.engine.proton.ProtonStealthRelay$** { *; }
-keep class io.aimobix.vpn.service.AimobixTileService { *; }
-keep class io.aimobix.vpn.worker.EngineUpdateWorker { *; }

# Strip verbose/debug logcat calls in release builds (keeps Log.i/w/e for diagnostics).
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}

# OkHttp warnings suppression.
-dontwarn okhttp3.**
-dontwarn okio.**

# Mozilla method: gomobile bindings (mobile.*) and the hev-socks5-tunnel JNI
# bridge bind native methods to Tun2Socks by name when the library loads.
-keep class io.aimobix.vpn.mozilla.Tun2Socks { *; }
-keep class mobile.** { *; }
-keep class mz.** { *; }
-keep interface mz.** { *; }
-keepclasseswithmembernames class * { native <methods>; }

# TorService native entry points and the separately shaded PT gomobile runtime.
-keep class org.torproject.jni.** { *; }
-keep class net.freehaven.tor.control.** { *; }
-keep class IPtProxy.** { *; }
-keep interface IPtProxy.** { *; }
-keep class pt.** { *; }
-keep interface pt.** { *; }
