import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// Automatically wire the real Lantern native engine when app/libs/liblantern.aar is present.
// Built automatically by GitHub Actions or via ./scripts/build-lantern-aar.sh.
val lanternAarFile = file("libs/liblantern.aar")
val hasLanternAar = lanternAarFile.exists()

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

android {
    namespace = "io.aimobix.vpn"
    compileSdk = 36

    defaultConfig {
        // Dedicated, permanent applicationId (never com.example.*) for Play Protect reputation stability.
        applicationId = "io.aimobix.vpn"
        minSdk = 24
        // API 36 keeps targetSdk within 1 level of Android 17 (API 37), avoiding Play Protect outdated-SDK warnings.
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0-draft"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true

        buildConfigField("boolean", "IS_DRAFT", "true")
        buildConfigField("boolean", "LANTERN_CORE_BUNDLED", hasLanternAar.toString())
        buildConfigField("String", "ENGINE_CHANNEL", "\"draft\"")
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

    androidResources {
        // Strip unused translations from AndroidX/Material/Compose to keep APKs lean.
        localeFilters += listOf("en", "fa")
    }

    // Build sleek per-ABI APKs instead of one fat universal APK (~50% smaller download per device).
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    sourceSets {
        getByName("main") {
            java.srcDir(if (hasLanternAar) "src/lanternFull/java" else "src/lanternPreview/java")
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
            // Keep R8 enabled with conservative rules for clean size & no suspicious debuggable flag.
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Never silently sign release APKs with debug.keystore (a known Play Protect false-positive trigger).
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
            // Compress libgojni.so inside the APK (same production choice as getlantern/lantern)
            // to dramatically reduce APK download size while keeping 16 KB ELF LOAD alignment.
            useLegacyPackaging = true
            excludes += listOf("**/x86/**", "**/x86_64/**", "**/mips/**", "**/mips64/**")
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

    // Also copy engine manifest as a bundled baseline asset so the app shows real metadata offline.
    sourceSets.getByName("main").assets.srcDir(rootProject.file("engine"))
}

dependencies {
    if (hasLanternAar) {
        implementation(files(lanternAarFile))
    }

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

    testImplementation(libs.junit)
}
