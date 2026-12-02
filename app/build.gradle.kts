import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.skyshield"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.skyshield"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        // MediaPipe ships large native libs per ABI; arm64 covers essentially every modern phone
        // (including the OnePlus 10 Pro). Remove this line to also support 32-bit / x86 devices.
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // Release APK signing: uses the keystore from the SKYSHIELD_* environment variables when present
    // (the GitHub workflow sets them); otherwise falls back to the local debug key so that
    // `assembleRelease` still produces an installable APK.
    signingConfigs {
        create("release") {
            val ks = System.getenv("SKYSHIELD_KEYSTORE")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("SKYSHIELD_STORE_PASS")
                keyAlias = System.getenv("SKYSHIELD_KEY_ALIAS")
                keyPassword = System.getenv("SKYSHIELD_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (System.getenv("SKYSHIELD_KEYSTORE") != null)
                signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = true }
    androidResources { noCompress += "tflite" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    // On-device object detection (TensorFlow Lite runtime wrapped by MediaPipe Tasks)
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
}

// The built-in detector model (EfficientDet-Lite0, COCO, ~13 MB) is downloaded once at build time
// instead of being committed to the repository.
val modelFile = layout.projectDirectory.file("src/main/assets/efficientdet_lite0.tflite").asFile
val downloadModel by tasks.registering {
    onlyIf { !modelFile.exists() || modelFile.length() < 1_000_000L }
    doLast {
        modelFile.parentFile.mkdirs()
        val url = "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/float32/1/efficientdet_lite0.tflite"
        URL(url).openStream().use { input -> modelFile.outputStream().use { input.copyTo(it) } }
        check(modelFile.length() > 1_000_000L) { "Model download looks incomplete" }
    }
}
tasks.named("preBuild") { dependsOn(downloadModel) }
