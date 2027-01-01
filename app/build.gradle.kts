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
        versionCode = 2
        versionName = "2.0"
        // лише 64-бітні телефони: інакше APK був би втричі більший
        ndk { abiFilters += "arm64-v8a" }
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.github.mik3y:usb-serial-for-android:3.7.0")
    implementation("com.google.ar:core:1.46.0")
    implementation("org.opencv:opencv:4.9.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.openpnp:opencv:4.9.0-0")
}

tasks.withType<Test> {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
}
