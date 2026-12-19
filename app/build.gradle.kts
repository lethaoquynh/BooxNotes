plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.booxnotes"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.booxnotes"
        minSdk = 29
        targetSdk = 29          // Android 10 như máy BOOX của bạn
        versionCode = 1
        versionName = "0.1"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
        packaging {
        resources.pickFirsts += setOf("META-INF/*")
        jniLibs.pickFirsts += setOf("**/libc++_shared.so")
    }
}

dependencies {
    // SDK bút BOOX (viết mượt, độ trễ thấp trên e-ink)
    implementation("com.onyx.android.sdk:onyxsdk-device:1.2.30")
    implementation("com.onyx.android.sdk:onyxsdk-pen:1.4.11")
    implementation("io.reactivex.rxjava2:rxjava:2.2.21")
    implementation("io.reactivex.rxjava2:rxandroid:2.1.1")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:4.3")
}
