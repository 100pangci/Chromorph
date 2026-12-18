// Chromorph LSPosed module.
//
// Built out-of-tree with Gradle and the Android plugin. It does not need the
// Chromium checkout. The supported build path is tools/build/build_module.py,
// which reaps every JVM it starts.
// (see the memory rule: every JVM must be reaped).

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.cem.loader"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.cem.loader"
        minSdk = 31
        targetSdk = 36
        val product = groovy.json.JsonSlurper().parse(project.file("../../version.json")) as Map<*, *>
        versionCode = product["version_code"] as Int
        versionName = product["version_name"] as String

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        // No externalNativeBuild block: there is no CMakeLists.txt here. The
        // native .so is built by tools/build/build_loader_native.py and placed
        // in lib/<abi>/ directly. A cmake block without a CMakeLists would make
        // Gradle fail with "path not found".
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),
                          "proguard-rules.pro")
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
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

dependencies {
    // Xposed API: compileOnly — provided by LSPosed at runtime.
    compileOnly(files("third_party/api-82.jar"))

    implementation("androidx.annotation:annotation:1.9.1")
    testImplementation("junit:junit:4.13.2")
}
