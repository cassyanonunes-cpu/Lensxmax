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
        // Número do build do GitHub Actions → cada APK publicado é uma versão maior que a anterior
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.0.$build"

        ndk {
            // Aparelho físico. Para rodar no emulador, acrescente "x86_64".
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Assinatura de produção: a chave fica SÓ nos segredos do GitHub (nunca no repositório).
    val keystoreFile = System.getenv("LENSMAX_KEYSTORE_FILE")?.let { file(it) }
    signingConfigs {
        if (keystoreFile != null && keystoreFile.exists()) {
            create("release") {
                storeFile = keystoreFile
                storeType = "PKCS12"
                storePassword = System.getenv("LENSMAX_KEYSTORE_PASSWORD")?.trim()
                keyAlias = "lensmax"
                keyPassword = System.getenv("LENSMAX_KEYSTORE_PASSWORD")?.trim()
            }
        }
    }

    buildTypes {
        release {
            // R8 desligado por enquanto: CameraX/ML Kit sem teste em aparelho com minificação.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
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

    // LiteRT (modelos próprios) entra quando houver um aprimorador local; hoje a IA usa ML Kit + Gemini.
}
