// app/build.gradle.kts — Lensmax
// Base: projeto "Empty Activity (Compose)" do Android Studio.
// Compose 1.12 (BOM 2026.08+) exige compileSdk 37 e AGP >= 9.1.1.

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    // AGP 9+ já embute o Kotlin (mesmo setup do COREMAX: AGP 9.2.0 + Kotlin 2.3.21).
}

android {
    namespace = "com.lensmax.camera"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.lensmax.camera"
        minSdk = 29          // Android 10: MediaStore com RELATIVE_PATH/IS_PENDING e API térmica
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        ndk {
            // Aparelho físico. Para rodar no emulador, acrescente "x86_64".
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Chave de debug fixa no repositório: cada APK do CI instala por cima do anterior.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            // Minificação + assinatura própria entram quando houver release de verdade.
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    // Modelos .tflite ficam sem compressão no APK → podem ser mapeados direto na memória (mmap).
    androidResources { noCompress += listOf("tflite") }
}

dependencies {
    // ---------- CameraX (estável: 1.6.2, já sobre CameraPipe) ----------
    val camerax = "1.6.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")     // + Camera2 interop (ISO, shutter, foco manual)
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")        // PreviewView
    implementation("androidx.camera:camera-video:$camerax")       // gravação de vídeo (Recorder)
    // Opcionais:
    // implementation("androidx.camera:camera-compose:$camerax")    // CameraXViewfinder nativo de Compose
    // implementation("androidx.camera:camera-extensions:$camerax") // Night/HDR do fabricante (quando expostos)

    // ---------- Jetpack Compose ----------
    val composeBom = platform("androidx.compose:compose-bom:2026.08.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // ---------- AndroidX base / Lifecycle ----------
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")

    // ---------- Coroutines ----------
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // ---------- EXIF (MediaStore é API do framework, sem dependência) ----------
    implementation("androidx.exifinterface:exifinterface:1.4.1")

    // ---------- IA on-device: ML Kit (modelos embutidos no APK, funcionam offline) ----------
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")  // máscara da pessoa
    implementation("com.google.mlkit:face-detection:16.1.7")             // contornos do rosto
    implementation("com.google.mlkit:pose-detection-accurate:18.0.0-beta5") // esqueleto (33 pontos)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2") // Task.await()

    // ---------- ML on-device: LiteRT (CompiledModel API, CPU/GPU/NPU) ----------
    implementation("com.google.ai.edge.litert:litert:2.3.0")
    implementation("com.google.ai.edge.litert:litert-gpu:2.3.0")   // aceleração por GPU (opcional)
}
