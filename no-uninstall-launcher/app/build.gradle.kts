plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.elliot.lockedlauncher"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.elliot.lockedlauncher"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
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
    kotlinOptions {
        jvmTarget = "17"
    }
}
// No AndroidX or other libraries: plain framework classes only, so there is
// nothing pulled in that could add a long-press menu or an "App info" action.
