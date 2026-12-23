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
    }
}

rootProject.name = "tesmaps"

include(":core-protocol")
include(":core-net")
include(":core-audio")
include(":core-telemetry")
include(":app")

project(":core-protocol").projectDir = file("android/core-protocol")
project(":core-net").projectDir = file("android/core-net")
project(":core-audio").projectDir = file("android/core-audio")
project(":core-telemetry").projectDir = file("android/core-telemetry")
project(":app").projectDir = file("android/app")
