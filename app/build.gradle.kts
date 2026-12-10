plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.aydaroos.vdup"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.aydaroos.vdup6"
        minSdk = 29
        targetSdk = 34
        versionCode = 6
        versionName = "6.0"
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
