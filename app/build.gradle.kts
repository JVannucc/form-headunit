plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.formendurance.headunit"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.formendurance.headunit"
        // Supports Galaxy S8 (API 28), S9 (API 29), Pixel 3 (API 31), Pixel 7/Pro (API 34+)
        minSdk = 28
        targetSdk = 34
        versionCode = 14
        versionName = "1.0.12"
    }

    // Release signing. The key never lives in the repository: it comes from the environment
    // (GitHub Actions secrets, or exported in your shell for a local release build).
    //   FORM_KEYSTORE_FILE      path to the .jks / .keystore file
    //   FORM_KEYSTORE_PASSWORD  its password
    //   FORM_KEY_ALIAS          the key's alias
    //   FORM_KEY_PASSWORD       the key's password
    // Without them a release build is unsigned and cannot be installed. Every release must be
    // signed with the SAME key: Android refuses an update signed with a different one, and a
    // dedicated (Device Owner) unit cannot be updated any other way.
    val releaseKeystore = System.getenv("FORM_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("FORM_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("FORM_KEY_ALIAS")
                keyPassword = System.getenv("FORM_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseKeystore != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

dependencies {
    // Deliberately minimal dependencies for <300ms cold start and tiny RAM/battery footprint.
    // Zero Google Play Services dependency — works on bare LineageOS or debloated stock Android.
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
