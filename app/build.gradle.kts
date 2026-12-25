plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.ultraflow"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.ultraflow"
        minSdk = 23
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
    androidResources {
        // fonts are loaded from assets; keep them uncompressed-safe
        noCompress += listOf("ttf")
    }
}

dependencies {
    // Unit tests only: the app itself has no third-party runtime dependencies (Android framework + Kotlin stdlib).
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
