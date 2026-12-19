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

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
