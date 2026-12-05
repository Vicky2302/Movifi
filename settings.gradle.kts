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

rootProject.name = "Movifi"

include(":core:model")
include(":core:protocol")
include(":core:database")
include(":core:server")
include(":core:buffer")
include(":core:client")
include(":core:diagnostics")
include(":core:compatibility")
include(":core:player")
include(":mobile")
include(":tv")
