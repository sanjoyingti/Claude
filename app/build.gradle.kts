plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.meera.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.meera.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") } // your phone + the test emulator
    }

    signingConfigs {
        // Fixed key so every new build installs over the previous one (keeps settings and keys).
        getByName("debug") {
            storeFile = file("meera.keystore")
            storePassword = "meeraandroid"
            keyAlias = "meera"
            keyPassword = "meeraandroid"
        }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources {
        // the VRM model and the wake-word model are already compressed
        noCompress += listOf("vrm", "mdl", "fst", "int", "conf", "mat", "dubm", "ie", "stats")
    }
    lint {
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // offline wake word ("Meera") — runs on the phone, no internet needed
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")
}
