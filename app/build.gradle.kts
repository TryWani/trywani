import com.android.build.api.variant.FilterConfiguration

plugins {
    id("com.android.application")
}

// The ABIs we ship. Each gets its own APK (a phone only needs one) plus a universal APK.
val abis = listOf("armeabi-v7a", "arm64-v8a", "x86_64")

// -Pupdraft.bundleModels=false leaves the speech models (~113 MB) out of the APK; the app then
// downloads them on first run (voice/ModelStore.kt). Bundled stays the default for instant startup.
val bundleModels = (findProperty("updraft.bundleModels") as String?)?.toBoolean() ?: true

android {
    namespace = "ai.updraft.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "ai.updraft.app"
        minSdk = 30 // Android 11: takeScreenshot + reliable gestures
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // Release signing comes from the environment (scripts/release.sh); nothing secret in git.
    signingConfigs {
        System.getenv("UPDRAFT_KEYSTORE")?.let { path ->
            create("release") {
                storeFile = file(path)
                storePassword = System.getenv("UPDRAFT_STORE_PASSWORD")
                keyAlias = System.getenv("UPDRAFT_KEY_ALIAS")
                keyPassword = System.getenv("UPDRAFT_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = true
        }
    }

    packaging {
        // JNA also ships ABIs no Android 11+ phone runs, and Moonshine has no 32-bit x86 build.
        jniLibs.excludes += listOf("lib/armeabi/**", "lib/mips/**", "lib/mips64/**", "lib/x86/**")
    }

    if (!bundleModels) androidResources.ignoreAssetsPatterns += listOf("!vosk-en", "!moonshine-en")

    // Unit tests run on the JVM; android.util.Log etc. return defaults instead of throwing.
    testOptions { unitTests.isReturnDefaultValues = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Distinct versionCodes per ABI APK (the store refuses two APKs with the same code):
// versionCode * 10 + 1/2/3, and + 0 for the universal one.
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters.find { it.filterType == FilterConfiguration.FilterType.ABI }?.identifier
            output.versionCode.set(output.versionCode.get()!! * 10 + (abis.indexOf(abi) + 1))
        }
    }
}

dependencies {
    // Offline "Hey Updraft" wake word (Apache-2.0). JNA is its native bridge (Apache-2.0 option).
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
    // On-device speech-to-text: Moonshine Tiny Streaming, English (MIT). "@aar" = the core library
    // only, without the appcompat / okhttp / WorkManager its download and UI helpers pull in.
    implementation("ai.moonshine:moonshine-voice:0.1.6@aar")

    // WebSocket for Gemini Live (Android has no java.net.http). Apache-2.0.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    // The real org.json for JVM tests (android.jar only has stubs there).
    testImplementation("org.json:json:20240303")
}
