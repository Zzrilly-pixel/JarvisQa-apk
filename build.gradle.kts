plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.erictech.jarvis.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.erictech.jarvis.android"
        // Android 9 = API 28. Pure JVM code, no native libraries: one APK runs on armeabi-v7a and arm64-v8a alike.
        minSdk = 28
        // 33 on purpose: Android 14's foreground-service-type rules apply to apps that target 34, and the target phone runs 9.
        targetSdk = 33
        versionCode = 1
        versionName = "0.2.12-android.1"
    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = false // unsigned: no signing key lives in this repo
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1") }
    lint { abortOnError = false }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
