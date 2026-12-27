// SPDX-License-Identifier: AGPL-3.0-only
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.bookedos.camera"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.bookedos.camera"
        // Built for BookedOS on the Palma. Nothing older ever runs it.
        minSdk = 34
        targetSdk = 36
        versionCode = 12
        versionName = "0.12.1"
        // the Palma is arm64 only; no other native code is packaged
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug {
            isMinifyEnabled = false
            // Not debuggable, as the other Booked apps: a debuggable app runs in a slow mode and is never compiled.
            isDebuggable = (project.findProperty("debuggable") as String?)?.toBoolean() ?: false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // tessdata is already compressed; storing it lets it be copied out without inflating
    androidResources { noCompress += listOf("traineddata", "ttf") }

    testOptions { unitTests { isIncludeAndroidResources = true; isReturnDefaultValues = true } }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":core"))
    implementation(project(":booked-ui"))
    implementation(libs.tesseract4android)
    testImplementation(libs.junit)
}
