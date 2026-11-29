plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uz.jarvis.mobile"
    compileSdk = 34

    defaultConfig {
        applicationId = "uz.jarvis.mobile"
        minSdk = 24
        targetSdk = 34
        versionCode = 9
        versionName = "3.1.0"
    }

    signingConfigs {
        create("jarvisFixed") {
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH") ?: "jarvis-mobile.jks"
            val ksFile = file(ksPath)
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("ANDROID_KEYSTORE_PASS") ?: ""
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "jarvis"
                keyPassword = System.getenv("ANDROID_KEY_PASS") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH") ?: "jarvis-mobile.jks"
            if (file(ksPath).exists()) {
                signingConfig = signingConfigs.getByName("jarvisFixed")
            }
        }
        debug {
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH") ?: "jarvis-mobile.jks"
            if (file(ksPath).exists()) {
                signingConfig = signingConfigs.getByName("jarvisFixed")
            }
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
}
