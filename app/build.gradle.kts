import java.net.URI
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// The test emulator needs x86_64: ./gradlew assembleRelease -ParinAbis=x86_64
val abis = (findProperty("arinAbis") as String? ?: "arm64-v8a").split(",")

android {
    namespace = "com.arin.player"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.arin.player2"
        minSdk = 26
        targetSdk = 35
        versionCode = 21
        versionName = "1.21"
        buildConfigField("String", "UPDATE_REPO", "\"sanjoyingti/Claude\"")
        buildConfigField("String", "UPDATE_TAG", "\"latest-arin-player\"")
        ndk { abiFilters += abis }
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }

    signingConfigs {
        // Always the same key, so each new build installs over the last one and keeps settings, models and subtitles.
        create("arin") {
            storeFile = file("arinplayer.keystore")
            storePassword = "arinplayer"
            keyAlias = "arinplayer"
            keyPassword = "arinplayer"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("arin")
        }
        debug { signingConfig = signingConfigs.getByName("arin") }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging {
        jniLibs.useLegacyPackaging = true // yt-dlp's Python and the maths libraries must be real files on the phone
        jniLibs.pickFirsts += "**/libc++_shared.so"
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
    androidResources { noCompress += "onnx" }
    lint { abortOnError = false }
    testOptions { unitTests.isReturnDefaultValues = true }
}

/** Speech library (1.13.8) from its own GitHub release; too big to keep in this repository. */
val sherpaAar = file("libs/sherpa-onnx-1.13.8.aar")
val fetchSherpa by tasks.registering {
    outputs.file(sherpaAar)
    doLast {
        if (!sherpaAar.exists()) {
            sherpaAar.parentFile.mkdirs()
            val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.13.8/sherpa-onnx-static-link-onnxruntime-1.13.8.aar"
            URI(url).toURL().openStream().use { i -> sherpaAar.outputStream().use { i.copyTo(it) } }
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(sherpaAar.readBytes()).joinToString("") { "%02x".format(it) }
        check(sha == "b22c3fc1b6a45666d28892bb2f7694beeb77a8362d7ebd77c1a5431ec9435471") {
            sherpaAar.delete()
            "sherpa-onnx download is damaged, run the build again"
        }
    }
}
// The sound model (CED, Apache 2.0) is too big for the repository.
val soundAssets = layout.projectDirectory.dir("libs/assets")
val fetchSounds by tasks.registering {
    val target = soundAssets.file("sounds.int8.onnx").asFile
    outputs.file(target)
    doLast {
        if (!target.exists()) {
            target.parentFile.mkdirs()
            val url = "https://huggingface.co/k2-fsa/sherpa-onnx-ced-small-audio-tagging-2024-04-19/resolve/main/model.int8.onnx"
            URI(url).toURL().openStream().use { i -> target.outputStream().use { i.copyTo(it) } }
        }
        val sha = MessageDigest.getInstance("SHA-256").digest(target.readBytes()).joinToString("") { "%02x".format(it) }
        check(sha == "ccb9f661014c047e5878a140eda1d816b5579a9ac32a196f062240872e32f489") {
            target.delete()
            "sound model download is damaged, run the build again"
        }
    }
}
android.sourceSets["main"].assets.srcDir(soundAssets)
tasks.named("preBuild") { dependsOn(fetchSherpa, fetchSounds) }

dependencies {
    implementation(files(sherpaAar).builtBy(fetchSherpa))
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("org.videolan.android:libvlc-all:3.6.0")
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
