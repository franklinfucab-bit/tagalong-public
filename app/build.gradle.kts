import java.text.SimpleDateFormat
import java.util.Date

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python")
}

android {
    namespace = "org.ee475.tagalong"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.ee475.tagalong"
        minSdk = 26
        targetSdk = 35
        // Minutes since 2026-01-01: every build is newer, so in-app OTA can compare versions.
        val minutes = ((System.currentTimeMillis() - 1767225600000L) / 60000L).toInt()
        versionCode = minutes
        versionName = "0.3-" + SimpleDateFormat("MMdd-HHmm").format(Date())
        // Honor 50 is arm64. Add "x86_64" here only if you need an emulator build.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    androidResources { noCompress += "onnx" }
}

chaquopy {
    defaultConfig {
        // The build machine needs Python of the SAME major.minor version.
        // Set CHAQUOPY_BUILD_PYTHON to its python.exe if `py -3.11` is not available.
        System.getenv("CHAQUOPY_BUILD_PYTHON")?.let { buildPython(it) }
        version = "3.11"
        pip {
            install("numpy")
        }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.github.mik3y:usb-serial-for-android:3.8.1")
    // B3: camera + person detection (YOLOX-Tiny, Apache-2.0, official ONNX in assets/)
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
}
