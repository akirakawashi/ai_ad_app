plugins {
    id("com.android.application")
}

android {
    namespace = "ic8.aiad.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "ic8.aiad.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
    }
}

dependencies {
    val camerax = "1.6.2"
    implementation("androidx.activity:activity:1.13.0")
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    // camera-view тянет fragment 1.1.0, а с версией ниже 1.3.0 lint не пропускает release-сборку.
    implementation("androidx.fragment:fragment:1.8.9")
}
