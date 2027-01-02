plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.gyroremote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.gyroremote"
        minSdk = 26
        targetSdk = 34
        versionCode = 17
        versionName = "4.4"
        // лише 64-бітні телефони: інакше APK був би втричі більший
        ndk { abiFilters += "arm64-v8a" }
    }

    // Плагін Android на сервері GitHub шукає ключ не в ~/.android, а деінде, і щоразу створював
    // новий: тоді APK не стає поверх старого. Тому шлях вказуємо прямо.
    val stableKey = File(System.getProperty("user.home"), ".android/debug.keystore")
    if (stableKey.exists()) {
        signingConfigs.getByName("debug") {
            storeFile = stableKey
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.github.mik3y:usb-serial-for-android:3.7.0")
    implementation("com.google.ar:core:1.46.0")
    implementation("org.opencv:opencv:4.9.0")
    // розпізнавання мови без інтернету
    implementation("com.alphacephei:vosk-android:0.3.75@aar")
    implementation("net.java.dev.jna:jna:5.18.1@aar")
    // голоси робота: рахує модель Piper, без інтернету
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.openpnp:opencv:4.9.0-0")
    // відкриває екрани без телефона: щоб APK, який падає відразу, не вийшов
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("org.khronos:opengl-api:gl1.1-android-2.1_r1")
}

tasks.withType<Test> {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}
