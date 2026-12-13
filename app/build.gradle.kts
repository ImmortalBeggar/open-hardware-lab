plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.openhwlab"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.openhwlab"
        // Android 5/6 (API 21-23) still get the sensor daemon, GLES compute and NNAPI.
        // LiteRT 2.x itself needs API 24; its calls are version-gated, so we keep the
        // manifest floor low and opt in to the library at runtime instead of dropping
        // genuinely old hardware from the pool.
        minSdk = 21
        targetSdk = 36
        versionCode = 21
        versionName = "0.21.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    // Two deliverables: 32-bit ARM (old 1GB tablets) and 64-bit ARM (modern phones).
    flavorDimensions += "abi"
    productFlavors {
        create("arm32") {
            dimension = "abi"
            ndk { abiFilters.clear(); abiFilters += listOf("armeabi-v7a") }
            versionNameSuffix = "-arm32"
        }
        create("arm64") {
            dimension = "abi"
            ndk { abiFilters.clear(); abiFilters += listOf("arm64-v8a") }
            versionNameSuffix = "-arm64"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }



    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

kotlin {
    jvmToolchain(21)
}

/**
 * AAR-shipped .so files (LiteRT) ignore ndk.abiFilters, so every flavor would ship
 * both ARM ABIs. Strip the foreign ABI per variant here — this is the supported AGP 9
 * hook and it applies only to that variant (no cross-flavor leakage).
 */
androidComponents {
    onVariants { variant ->
        val isArm32 = variant.name.contains("arm32", ignoreCase = true)
        val strip = if (isArm32) listOf("arm64-v8a", "x86", "x86_64")
                    else listOf("armeabi-v7a", "x86", "x86_64")
        variant.packaging.jniLibs.excludes.addAll(strip.map { "lib/$it/**" })
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // AGP 9 ships Kotlin 2.2, while the LiteRT 2.4.2 AAR is built with Kotlin 2.4.
        // We only reach it through reflection, so the metadata check is not meaningful.
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    // LiteRT 2.x: CPU/GPU/NNAPI run everywhere, and CompiledModel is the official
    // vendor-abstracted NPU path (Qualcomm HTP, MediaTek APU, Google Tensor).
    // The vendor runtime libraries are downloaded on demand (see NpuPacks.kt), so
    // the APK stays small and we never mirror proprietary binaries.
    implementation("com.google.ai.edge.litert:litert:2.4.2")
    implementation("com.google.ai.edge.litert:litert-gpu:2.4.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
}
