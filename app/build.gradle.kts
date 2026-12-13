plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    // ...
    aaptOptions {
        noCompress "tflite"
    }
    // Для новых версий Android Gradle Plugin (AGP 8+):
    // androidResources {
    //     noCompress += "tflite"
    // }
}

    defaultConfig {
        applicationId = "com.qin.rubscanner"
        minSdk = 26
        targetSdk = 33
        versionCode = 1
        versionName = "1.0"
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
    androidResources {
        noCompress += "tflite"
    }
}

dependencies {
    // Основной движок TFLite (понимает FULLY_CONNECTED v12)
    implementation 'org.tensorflow:tensorflow-lite:2.16.1'
    
    // Если в проекте используются эти модули — обновите их тоже, 
    // иначе при сборке будет конфликт версий:
    implementation 'org.tensorflow:tensorflow-lite-support:0.4.4'
    // implementation 'org.tensorflow:tensorflow-lite-gpu:2.16.1'
}

    // CameraX
    val cameraxVersion = "1.3.1"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // TensorFlow Lite (офлайн-распознавание)
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("org.tensorflow:tensorflow-lite-support:0.4.4")
}
