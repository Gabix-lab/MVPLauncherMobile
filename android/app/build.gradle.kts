plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "me.gabix.mvplauncher"
    compileSdk = 34

    defaultConfig {
        applicationId = "me.gabix.mvplauncher"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "0.0.2"

        // Csak a Rust híd által támogatott ABI-k. A jniLibs/<ABI>/libandroid_bridge.so
        // fájlokat a cargo-ndk teszi be (build-android.ps1), nem a Gradle.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a", "x86_64")
        }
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

    // A Pojav-féle renderelő könyvtárakat (libpojavexec, libgl4es_114,
    // liblwjgl, libopenal…) a natív kód abszolút útvonalról dlopen-olja,
    // ezért az APK-ból ki kell csomagolni őket a natív könyvtárba.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // Szándékosan nincs külső függőség: csak framework osztályok (Activity,
    // Handler, org.json) és az app saját Rust könyvtára.
}

dependencies {
}