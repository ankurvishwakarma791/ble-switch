plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.example.bleswitch"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.example.bleswitch"
        minSdk = 23
        targetSdk = 34
        versionCode = 6
        versionName = "2.4"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
