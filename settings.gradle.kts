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

rootProject.name = "VehicleWatch"

include(":app")
include(":core:model")
include(":core:crypto")
include(":core:network")
include(":core:proximity")
include(":core:data")
include(":feature:enrollment")
include(":feature:dashboard")
include(":feature:voice")
include(":feature:settings")
