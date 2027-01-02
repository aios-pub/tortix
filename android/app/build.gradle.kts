import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.tortix.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.tortix.app"
        // minSdk == targetSdk == 28 on purpose: apps targeting API 29+ may not execute files
        // in their own data directory (W^X), which the Linux userland needs. This is the
        // same choice Termux makes and the reason the app is distributed directly, not
        // through app stores.
        minSdk = 28
        targetSdk = 28
        versionCode = 16
        versionName = "0.1.16"

        ndk {
            // The rootfs images and proot are arm64 only.
            abiFilters += "arm64-v8a"
        }

        // Download URL of the default rootfs image; override with -Ptortix.imageUrl=...
        // in local.gradle, gradle.properties or on the command line.
        buildConfigField(
            "String",
            "DEFAULT_IMAGE_URL",
            "\"" + (providers.gradleProperty("tortix.imageUrl").getOrElse("")) + "\"",
        )

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // proot and its loader are executed, not loaded: they must sit on disk as real
    // files in the native library directory.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // Shizuku: lets Tortix run one-time system fixes (phantom-process limit) via a
    // user-started ADB-identity server, without a computer. Apache-2.0.
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    val composeBom = platform("androidx.compose:compose-bom:2025.01.00")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Rootfs image extraction: tar (Commons Compress) with zstd compression (zstd-jni).
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("com.github.luben:zstd-jni:1.5.7-4@aar")

    testImplementation("junit:junit:4.13.2")
}
