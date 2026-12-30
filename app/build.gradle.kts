plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.naomi.duma"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.naomi.duma"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.1.5"

        // Vosk ships native libs; keep the APK to phone ABIs.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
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

    packaging {
        jniLibs {
            // Vosk .so files load more reliably unpacked on some OEM ROMs.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.47")
}
