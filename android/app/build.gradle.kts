plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.hotdrop.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hotdrop.android"
        minSdk = 29
        targetSdk = 36
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 4
        versionName = (project.findProperty("versionName") as String?)?.takeIf { it.isNotBlank() } ?: "2.0.3"

        testInstrumentationRunner = "android.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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
    // Intentionally zero external AndroidX/Maven dependencies so the app builds
    // identically in Gradle CI and locally in Termux (aapt2 + kotlinc + d8).
    testImplementation("junit:junit:4.13.2")
}
