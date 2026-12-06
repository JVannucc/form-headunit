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
        versionCode = 12
        versionName = "1.0.10"
    }

    buildTypes {
        release {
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
