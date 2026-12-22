// hev-socks5-tunnel (MIT, from armanlife/arman-vpn-client): userspace TCP/IP stack
// (lwIP) that reads the VPN's TUN device and opens a SOCKS5 connection to the
// Mozilla core for every TCP connection and UDP flow. Built as its own module so
// the app's OpenVPN CMake build and this ndk-build can coexist.
plugins {
    id("com.android.library")
}

// Same ABI choice as :app so every split APK gets the matching .so.
val targetAbiFilter = providers.gradleProperty("targetAbi").orNull

android {
    namespace = "io.aimobix.vpn.hev"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        minSdk = 24
        ndk {
            if (targetAbiFilter != null) abiFilters += targetAbiFilter
            else abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        externalNativeBuild {
            ndkBuild {
                targets += "hev-socks5-tunnel"
                arguments += listOf("REV_ID=2.21.0", "APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true")
                // The library binds its native methods to Tun2Socks by name when it loads.
                cFlags += listOf("-O3", "-DPKGNAME=io/aimobix/vpn/mozilla", "-DCLSNAME=Tun2Socks")
            }
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = file("Android.mk")
        }
    }
}
