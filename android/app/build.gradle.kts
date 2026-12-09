plugins {
    id("com.android.application") version "9.2.0"
}

android {
    namespace = "io.github.automaticcopycamera"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.automaticcopycamera"
        minSdk = 29
        targetSdk = 37
        versionCode = 8
        versionName = "0.8.0"
    }

    val signingFile = providers.environmentVariable("ACC_SIGNING_FILE").orNull
    if (signingFile != null) {
        signingConfigs.create("distribution") {
            storeFile = file(signingFile)
            storePassword = providers.environmentVariable("ACC_SIGNING_PASSWORD").get()
            keyAlias = providers.environmentVariable("ACC_SIGNING_ALIAS").get()
            keyPassword = storePassword
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("distribution")
    }
}

dependencies {
    val camera = "1.7.0"
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.camera:camera-camera2:$camera")
    implementation("androidx.camera:camera-lifecycle:$camera")
    implementation("androidx.camera:camera-view:$camera")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.webrtc-sdk:android:150.7871.01")
    implementation("info.guardianproject:tor-android:0.4.9.17.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
