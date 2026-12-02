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
    }
}

rootProject.name = "pathscan"

include(":core")

// The Android app needs the Android SDK and Google's Maven repository. Pass
// -PcoreOnly to build and test just the pure-Kotlin protocol core on a machine
// that has neither (CI always builds both).
if (!providers.gradleProperty("coreOnly").isPresent) {
    include(":app")
}
