plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tonixlab.karaoke"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tonixlab.karaoke"
        minSdk = 29
        targetSdk = 34
        versionCode = 6
        versionName = "1.5"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    // One permanent key, so every new build installs over the old one (no uninstalling).
    signingConfigs {
        create("karaoke") {
            storeFile = file("../keystore/karaoke.keystore")
            storePassword = "karaoke"
            keyAlias = "karaoke"
            keyPassword = "karaoke"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("karaoke")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("karaoke")
        }
    }
}
