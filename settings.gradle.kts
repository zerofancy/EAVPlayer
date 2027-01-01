pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.zerofancy.updater-suite") }
        }
    }
}

rootProject.name = "EAVPlayer"

include(":eav-core", ":eav-cli", ":server", ":app")
