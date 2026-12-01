import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.layeredmidwest.hubsatellite"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.layeredmidwest.hubsatellite"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // The S10e is arm64; skipping the other ABIs cuts onnxruntime out of most of the APK.
        ndk { abiFilters += "arm64-v8a" }
    }

    // CI writes the keystore from the SIGNING_KEYSTORE_B64 secret. Every build must use the same key,
    // or Android refuses to update the installed app. Without it we fall back to the (per-machine) debug key.
    val releaseKeystore = System.getenv("SIGNING_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (releaseKeystore != null) create("release") {
            storeFile = releaseKeystore
            storePassword = System.getenv("SIGNING_PASSWORD")
            keyAlias = System.getenv("SIGNING_ALIAS") ?: "hub"
            keyPassword = System.getenv("SIGNING_PASSWORD")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
}

// Downloads the openWakeWord ONNX models into assets the first time you build.
val modelDir = file("src/main/assets/models")
val downloadWakeWordModels by tasks.registering {
    val base = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1"
    val required = listOf("melspectrogram.onnx", "embedding_model.onnx", "hey_jarvis_v0.1.onnx")
    val optional = listOf("alexa_v0.1.onnx", "hey_mycroft_v0.1.onnx", "hey_rhasspy_v0.1.onnx")
    outputs.dir(modelDir)
    doLast {
        modelDir.mkdirs()
        (required + optional).forEach { name ->
            val f = File(modelDir, name)
            if (!f.exists()) {
                try {
                    URL("$base/$name").openStream().use { input -> f.outputStream().use { input.copyTo(it) } }
                    println("Downloaded $name")
                } catch (e: Exception) {
                    f.delete()
                    if (name in required) throw GradleException("Could not download $name: ${e.message}")
                    println("Skipped optional model $name: ${e.message}")
                }
            }
        }
    }
}
tasks.named("preBuild") { dependsOn(downloadWakeWordModels) }

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
}
