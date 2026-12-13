plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.openhwlab"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.openhwlab"
        minSdk = 21
        targetSdk = 36
        versionCode = 20
        versionName = "0.20.0"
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
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.material)
    implementation(libs.androidx.recyclerview)
    // LiteRT (TensorFlow Lite) runtime: local NPU (NNAPI) + GPU delegate inference.
    implementation("com.google.ai.edge.litert:litert:1.0.1")
    implementation("com.google.ai.edge.litert:litert-gpu:1.0.1")
}
