# Keep gomobile / Lantern Radiance / sing-box JNI bindings and callback interfaces intact.
-keep class lantern.io.** { *; }
-keep interface lantern.io.** { *; }
-keep class go.** { *; }
-keep interface go.** { *; }

# Keep VPN service & Quick Settings tile entry points.
-keep class io.aimobix.vpn.service.AimobixVpnService { *; }
-keep class io.aimobix.vpn.service.AimobixTileService { *; }
-keep class io.aimobix.vpn.worker.EngineUpdateWorker { *; }

# OkHttp warnings suppression.
-dontwarn okhttp3.**
-dontwarn okio.**
