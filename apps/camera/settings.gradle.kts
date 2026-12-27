// SPDX-License-Identifier: AGPL-3.0-only
pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Tesseract4Android (Apache-2.0: Tesseract 5 + Leptonica built for Android), only that group from here
        maven("https://jitpack.io") { content { includeGroup("cz.adaptech.tesseract4android") } }
    }
}

rootProject.name = "camera"
// core: page geometry (paper detection, homography, straightening), the Gray and Text looks, the scan draft, the OCR
// result model and the EPUB and text writers, with no Android dependency, so all of it is tested on the Mac.
include(":core")
// app: Camera2, the finder, the scan screens, OCR (Tesseract4Android) and the PDF export, one APK.
// booked-ui: the shared house style library, taken as a source project (libs/booked-ui/README.md).
include(":app")
include(":booked-ui")
project(":booked-ui").projectDir = file("../../libs/booked-ui/lib")
