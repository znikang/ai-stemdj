plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ONNX Runtime native libs (keep in sync with ORT_VERSION in CMakeLists.txt).
// arm64: QNN build (Snapdragon NPU) + Qualcomm's QNN runtime; x86_64: plain build.
val ortVersion = "1.29.0"
val qnnVersion = "2.42.0"  // what onnxruntime-android-qnn 1.29.0 is built against (its POM)

val ortNative: Configuration by configurations.creating { isTransitive = false }
val ortJniDir = layout.buildDirectory.dir("ortJniLibs")

val extractOrtNative by tasks.registering(Sync::class) {
    into(ortJniDir)
    from({ ortNative.filter { it.name.startsWith("onnxruntime-android-qnn") }.map { zipTree(it) } }) {
        include("jni/arm64-v8a/libonnxruntime.so")
    }
    from({ ortNative.filter { it.name.startsWith("onnxruntime-android-$ortVersion") }.map { zipTree(it) } }) {
        include("jni/x86_64/libonnxruntime.so")
    }
    from({ ortNative.filter { it.name.startsWith("qnn-runtime") }.map { zipTree(it) } }) {
        // HTP (NPU) backend only, for Hexagon v73+ (Snapdragon 8 Gen 2 and newer).
        include(
            "jni/arm64-v8a/libQnnHtp.so",
            "jni/arm64-v8a/libQnnHtpPrepare.so",
            "jni/arm64-v8a/libQnnSystem.so",
            "jni/arm64-v8a/libQnnHtpV7*",
            "jni/arm64-v8a/libQnnHtpV8*",
        )
    }
    eachFile { path = path.removePrefix("jni/") }
    includeEmptyDirs = false
    doLast {
        ortJniDir.get().asFile.walkTopDown().filter { it.isFile }
            .forEach { println("ORT/QNN native: ${it.relativeTo(ortJniDir.get().asFile)} ${it.length() / 1024} KB") }
    }
}

android {
    namespace = "com.example.stemdj"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.stemdj"
        minSdk = 26
        targetSdk = 35
        // CI build number + commit, shown in the app and in crash/NPU reports.
        val runNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        val commit = System.getenv("GITHUB_SHA")?.take(7) ?: "local"
        versionCode = runNumber
        versionName = "build $runNumber ($commit)"

        ndk {
            // arm64 = real phones, x86_64 = emulator
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // Oboe's prefab package requires the shared C++ runtime.
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    // Fixed debug key so every CI build can be installed over the previous one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        compose = true
        prefab = true // lets CMake find_package(oboe)
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // Keep the models uncompressed in the APK so they can be copied fast.
    androidResources {
        noCompress += listOf("bin", "onnx")
    }

    packaging {
        jniLibs {
            // Extract .so files to disk on install: the Hexagon DSP loads the
            // QNN skel libraries by path (ADSP_LIBRARY_PATH), not from the APK.
            useLegacyPackaging = true
            // In case AGP also picks up the .so CMake links against (same file).
            pickFirsts += "**/libonnxruntime.so"
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(ortJniDir)
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.google.oboe:oboe:1.9.3")
    ortNative("com.microsoft.onnxruntime:onnxruntime-android-qnn:$ortVersion@aar")
    ortNative("com.microsoft.onnxruntime:onnxruntime-android:$ortVersion@aar")
    ortNative("com.qualcomm.qti:qnn-runtime:$qnnVersion@aar")

    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}

tasks.named("preBuild") { dependsOn(extractOrtNative) }
