plugins {
    id("com.android.application")
}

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

    // Unit tests run on the JVM; android.util.Log etc. return defaults instead of throwing.
    testOptions { unitTests.isReturnDefaultValues = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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
}
