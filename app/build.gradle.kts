plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.trechos"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "dev.trechos"
        minSdk = 24
        targetSdk = 35
        versionCode = 2
        versionName = "0.2"
        // o ONNX Runtime traz bibliotecas nativas para cada processador: só os de celular
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    // o modelo do rosto (.task) vai no APK como está (já é compactado)
    androidResources { noCompress += listOf("task") }
    buildFeatures {
        compose = true
    }
}

dependencies {
    // O teclado em si usa só Views (leve). Compose é usado apenas na tela de configurações.
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.haze)
    implementation(libs.haze.glass)
    implementation(libs.phosphor.compose)
    // modelo de frases rodando no aparelho
    implementation(libs.onnxruntime.android)
    // experimento do olhar (Ajustes → Experimentos): câmera + detector de rosto, tudo no aparelho
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    implementation(libs.mediapipe.tasks.vision)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
