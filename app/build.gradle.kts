import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Automatically wire the real Lantern native engine when app/libs/liblantern.aar is present.
val lanternAarFile = file("libs/liblantern.aar")
val hasLanternAar = lanternAarFile.exists()
// Mozilla method: the bundled Go core (gomobile bind) built by CI into libs/core.aar.
val mozillaCoreAarFile = file("libs/core.aar")
val hasMozillaCoreAar = mozillaCoreAarFile.exists()
val torGenerated = file("build/generated/aimobix-tor")
// SlipNet method: the Go CLI built by CI into a native library per ABI.
val slipnetGenerated = file("build/generated/aimobix-slipnet")
val hasSlipnetCore = file("${slipnetGenerated}/jni/arm64-v8a/libslipnet.so").isFile &&
    file("${slipnetGenerated}/jni/armeabi-v7a/libslipnet.so").isFile
val torPtAar = file("libs/iptproxy-shaded.aar")
val hasTorCore = torPtAar.isFile && file("${torGenerated}/compat/java/org/torproject/jni/TorService.java").isFile &&
    file("${torGenerated}/jni/arm64-v8a/libtor.so").isFile && file("${torGenerated}/jni/armeabi-v7a/libtor.so").isFile

val lanternManifestText = rootProject.file("engine/lantern-manifest.json")
    .takeIf { it.exists() }
    ?.readText(Charsets.UTF_8)
    .orEmpty()
val lanternCoreVersion = Regex("\"upstreamReleaseTag\"\\s*:\\s*\"([^\"]+)\"")
    .find(lanternManifestText)
    ?.groupValues
    ?.getOrNull(1)
    ?.trim()
    ?.removePrefix("v")
    ?.takeIf { it.isNotBlank() }
    ?: "11.0.0"

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use(::load)
    }
}

fun signingProp(propKey: String, envKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() }
        ?: keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }

val releaseStorePath = signingProp("storeFile", "AIMOBIX_KEYSTORE_PATH")
val releaseStorePassword = signingProp("storePassword", "AIMOBIX_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingProp("keyAlias", "AIMOBIX_KEY_ALIAS")
val releaseKeyPassword = signingProp("keyPassword", "AIMOBIX_KEY_PASSWORD")
val hasReleaseSigning =
    releaseStorePath != null &&
        releaseStorePassword != null &&
        releaseKeyAlias != null &&
        releaseKeyPassword != null

val aimobixVersionCode = (System.getenv("AIMOBIX_VERSION_CODE")?.toIntOrNull() ?: 1).coerceAtLeast(1)

android {
    namespace = "io.aimobix.vpn"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.aimobix.vpn"
        minSdk = 24
        targetSdk = 36
        versionCode = aimobixVersionCode
        // Keep the user-facing version clean; versionCode still increases for updates.
        versionName = "1.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
        // Three install targets, built as three separate APKs by CI:
        //   -PtargetAbi=arm64-v8a | -PtargetAbi=armeabi-v7a | no property = universal (both).
        // (AGP's `splits {}` path feeds CMake a legacy ABI list on this toolchain — CXX1201 —
        // so ABI selection stays on the proven abiFilters mechanism.)
        val targetAbiFilter = providers.gradleProperty("targetAbi").orNull
        ndk {
            if (targetAbiFilter != null) abiFilters += targetAbiFilter
            else abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }

        buildConfigField("boolean", "IS_DRAFT", "false")
        buildConfigField("boolean", "LANTERN_CORE_BUNDLED", hasLanternAar.toString())
        buildConfigField("boolean", "MOZILLA_CORE_BUNDLED", hasMozillaCoreAar.toString())
        buildConfigField("boolean", "TOR_CORE_BUNDLED", hasTorCore.toString())
        buildConfigField("String", "LANTERN_CORE_VERSION", "\"$lanternCoreVersion\"")
        buildConfigField("String", "ENGINE_CHANNEL", "\"stable\"")
        buildConfigField(
            "String",
            "ENGINE_MANIFEST_URL",
            "\"https://api.github.com/repos/Aimobixnet517/Aimobix/contents/engine/lantern-manifest.json\""
        )
        buildConfigField(
            "String",
            "RELEASES_URL",
            "\"https://github.com/Aimobixnet517/Aimobix/releases\""
        )
    }

    // OpenVPN methods (Proton OpenVPN): native OpenVPN3 core (fetched by scripts/fetch-openvpn-deps.sh).
    // NDK/CMake versions match the CI toolchain (android-actions/setup-android packages).
    ndkVersion = "28.2.13676358"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Emit a conventional, standalone arm64 APK with no ABI split metadata.

    androidResources {
        localeFilters += listOf("en", "fa")
    }

    sourceSets {
        getByName("main") {
            java.srcDir(if (hasLanternAar) "src/lanternFull/java" else "src/lanternPreview/java")
        java.srcDir(if (hasMozillaCoreAar) "src/mozillaCore/java" else "src/mozillaPreview/java")
            java.srcDir(if (hasTorCore) "src/torFull/java" else "src/torPreview/java")
            if (hasTorCore) {
                java.srcDir("${torGenerated}/compat/java")
                jniLibs.srcDir("${torGenerated}/jni")
                assets.srcDir("${torGenerated}/assets")
            }
            if (hasSlipnetCore) {
                jniLibs.srcDir("${slipnetGenerated}/jni")
            }
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                val resolved = file(releaseStorePath!!).takeIf { it.isAbsolute }
                    ?: rootProject.file(releaseStorePath)
                storeFile = resolved
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-dev"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += listOf("**/x86/**", "**/x86_64/**", "**/mips/**", "**/mips64/**")
            // The SlipNet CLI is exec'd from nativeLibraryDir; stripping would also
            // drop the Go build id the binary needs for its own panic traces.
            if (hasSlipnetCore) {
                keepDebugSymbols += "**/libslipnet.so"
            }
        }
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/INDEX.LIST",
                "/META-INF/DEPENDENCIES",
                "DebugProbesKt.bin",
            )
        }
    }

    sourceSets.getByName("main").assets.srcDir(rootProject.file("engine"))
}

// Assign distinct monotonic versionCodes per ABI split so arm64-v8a & armeabi-v7a coexist cleanly.
val abiVersionOffsets = mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2)
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters
                .find { it.filterType == com.android.build.api.variant.FilterConfiguration.FilterType.ABI }
                ?.identifier
            val offset = abiVersionOffsets[abi] ?: 0
            output.versionCode.set(aimobixVersionCode * 10 + offset)
        }
    }
}

dependencies {
    if (hasLanternAar) {
        implementation(files(lanternAarFile))
    }
    if (hasMozillaCoreAar) {
        implementation(files(mozillaCoreAarFile))
    }
    if (hasTorCore) implementation(files(torPtAar))
    implementation("androidx.localbroadcastmanager:localbroadcastmanager:1.1.0")
    implementation(project(":hev-socks5-tunnel"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.okhttp)
    // In-app browser sign-in: WebView proxy override through the core's
    // sign-in proxy (accounts.firefox.com may be blocked directly).
    implementation("androidx.webkit:webkit:1.15.0")
    implementation(libs.wireguard.tunnel)
    implementation(libs.eddsa)
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(libs.junit)
}
