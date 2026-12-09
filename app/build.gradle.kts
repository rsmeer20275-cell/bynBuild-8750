plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lynx.yemenbuild"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lynx.yemenbuild"
        minSdk = 24
        targetSdk = 34
        versionCode = 15
        versionName = "1.6.6-NativeGemini"
    }

    signingConfigs {
        create("yemenbuild") {
            storeFile = file("yemenbuild.keystore")
            storePassword = "yemen_build_keystore_2026"
            keyAlias = "yb_key"
            keyPassword = "yemen_build_keystore_2026"
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("yemenbuild")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("yemenbuild")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.google.android.material:material:1.11.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
}
