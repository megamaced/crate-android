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
        // Nextcloud's Android-SingleSignOn library is only published here.
        maven("https://jitpack.io") {
            content {
                includeGroup("com.github.nextcloud")
            }
        }
    }
}

rootProject.name = "Crate"
include(":app")
