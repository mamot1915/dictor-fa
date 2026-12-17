plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.dictorfa.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "ir.dictorfa.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Self-signed so the APK installs directly (sideload). Replace with your own key to publish.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // The same two model files the Windows app embeds; they are not copied, only referenced.
    sourceSets["main"].assets.srcDir("../../assets/models")
    androidResources { noCompress += listOf("gz") }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs.useLegacyPackaging = true }
}
