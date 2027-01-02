plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

import java.io.File
import java.util.Properties

android {
    namespace = "com.multitts.assigner"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.multitts.assigner"
        minSdk = 26
        targetSdk = 34
        versionCode = 43
        versionName = "8.10.2"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    val localProps = Properties().apply {
        val propsFile = rootProject.file("local.properties")
        if (propsFile.exists()) propsFile.inputStream().use { load(it) }
    }
    val localDebugKeystore = listOfNotNull(
        System.getenv("MULTITTS_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }?.let { File(it) },
        localProps.getProperty("keystore.path")?.takeIf { it.isNotBlank() }?.let { File(it) },
        System.getenv("ANDROID_USER_HOME")?.takeIf { it.isNotBlank() }?.let { File(it, "debug.keystore") },
        System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { File(it, ".android/debug.keystore") }
    ).firstOrNull { it.exists() }
    signingConfigs {
        if (localDebugKeystore != null) {
            create("releaseCompat") {
                storeFile = localDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (localDebugKeystore != null) {
                signingConfig = signingConfigs.getByName("releaseCompat")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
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
        compose = true
    }
    lint {
        checkReleaseBuilds = false
    }
    androidResources {
        noCompress += listOf("onnx", "zip")
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            pickFirsts += listOf("**/libc++_shared.so")
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    exclude(
        "**/com/multitts/assigner/tts/**",
        "**/com/multitts/assigner/voicepack/**",
        "**/com/multitts/assigner/proxy/rules/AutoSoundEffectMatcher.kt",
        "**/com/multitts/assigner/proxy/AutoSoundEffectMatcherTest.kt",
        "**/com/multitts/assigner/proxy/WavAudioUtilsMixTest.kt"
    )
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.6")
    implementation("androidx.activity:activity-compose:1.9.2")

    // Jetpack Compose BOM
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.navigation:navigation-compose:2.8.1")

    // Room 本地持久化
    val roomVersion = "2.6.1"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // 协程、JSON 序列化、ONNX 深度学习推理、端侧 GGUF(llama.cpp) 推理与网络客户端
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
    implementation("dev.ffmpegkit-maintained:llama-android:0.1.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Shizuku 官方 SDK（用于免 Root 弹窗授权与直读 MultiTTS 私有目录）
    val shizukuVersion = "13.1.5"
    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")

    // 单元测试（含桌面端 ONNX Runtime 真模型实测）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlin:kotlin-test:2.0.20")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.19.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "2048m"
}
