plugins {
    // AGP 9 compiles Kotlin itself ("built-in Kotlin"), so no kotlin-android plugin here.
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "at.koerb.android"
    compileSdk {
        // Compose Material 3 1.5 needs Android API 37.1+ to compile against (targetSdk is separate)
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = "at.koerb"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 7
        versionName = "0.4.1"

        // Text recognition brings about 4 MB of native code per processor type. These two are what phones have.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Phase 5: real signing config for friends' builds. Until then release uses the debug key.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.play.services.code.scanner)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.play.services.mlkit.barcode)
    implementation(libs.androidx.fragment)
}
