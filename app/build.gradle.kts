plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ONNX Runtime native libs (keep in sync with ORT_VERSION in CMakeLists.txt).
// Plain ORT for all ABIs; on arm64 the NPU comes from Qualcomm's QNN plugin
// execution provider plus the QNN runtime (HTP backend). The Microsoft
// built-in QNN build (QNN 2.42) crashed the DSP on a Galaxy Z Fold 8.
val ortVersion = "1.32.0"
val qnnPluginVersion = "2.8.0"  // com.qualcomm.qti:onnxruntime-android-qnn (plugin EP)
val qnnVersion = "2.52.0"       // com.qualcomm.qti:qnn-runtime

val ortNative: Configuration by configurations.creating { isTransitive = false }
val ortJniDir = layout.buildDirectory.dir("ortJniLibs")

val extractOrtNative by tasks.registering(Sync::class) {
    into(ortJniDir)
    from({ ortNative.filter { it.name.startsWith("onnxruntime-android-$ortVersion") }.map { zipTree(it) } }) {
        include("jni/arm64-v8a/libonnxruntime.so", "jni/x86_64/libonnxruntime.so")
    }
    from({ ortNative.filter { it.name.startsWith("onnxruntime-android-qnn") }.map { zipTree(it) } }) {
        include("jni/arm64-v8a/libonnxruntime_providers_qnn.so")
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
        val runNumber = System.getenv("GITHUB_RUN_NUMBER")
        val commit = System.getenv("GITHUB_SHA")?.take(7)
            ?: runCatching {
                // Local build: the checked-out commit, so a crash report shows whether
                // the phone really runs the latest pull.
                val p = ProcessBuilder("git", "rev-parse", "--short=7", "HEAD").directory(rootDir).start()
                p.inputStream.bufferedReader().readText().trim().takeIf { p.waitFor() == 0 && it.isNotEmpty() }
            }.getOrNull() ?: "local"
        // Minutes since mid-2025: grows for CI and local builds alike, so either can
        // be installed over the other (versionCode must never go down).
        versionCode = ((System.currentTimeMillis() / 60_000L) - 29_000_000L).toInt()
        // (no java.* here: inside android {} "java" is the Gradle java extension)
        val builtAt = String.format("%tm-%<td %<tH:%<tM", System.currentTimeMillis())
        versionName = if (runNumber != null) "build $runNumber ($commit)" else "local $commit · $builtAt"

        ndk {
            // arm64 = real phones, x86_64 = emulator
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                // Oboe's prefab package requires the shared C++ runtime.
                arguments += listOf("-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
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
        noCompress += listOf("bin", "onnx", "txt")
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
    implementation("org.apache.commons:commons-compress:1.27.1")  // SenseVoice download (.tar.bz2)
    ortNative("com.microsoft.onnxruntime:onnxruntime-android:$ortVersion@aar")
    ortNative("com.qualcomm.qti:onnxruntime-android-qnn:$qnnPluginVersion@aar")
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
