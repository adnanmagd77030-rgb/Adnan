plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.aydaroos.vdup"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.aydaroos.vdup5"
        minSdk = 29
        targetSdk = 34
        versionCode = 5
        versionName = "5.0"
    }
    buildTypes {
        getByName("release") { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
