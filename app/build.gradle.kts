import java.util.Properties

plugins {
    id("com.android.application")
}

// Адрес и токен отладочного сервера живут в local.properties, который не попадает в git:
// debugServer.url=http://<IP>:8000 и debugServer.token=<токен из .env сервера>.
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localString(name: String) = "\"${localProperties.getProperty(name, "")}\""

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

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            buildConfigField("String", "DEBUG_SERVER_URL", localString("debugServer.url"))
            buildConfigField("String", "DEBUG_SERVER_TOKEN", localString("debugServer.token"))
        }
        release {
            buildConfigField("String", "DEBUG_SERVER_URL", "\"\"")
            buildConfigField("String", "DEBUG_SERVER_TOKEN", "\"\"")
        }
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
    implementation("androidx.work:work-runtime:2.12.0")
}
