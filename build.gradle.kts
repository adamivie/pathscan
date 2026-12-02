// All plugins are put on the root classpath so the Kotlin Android plugin and the
// Android Gradle Plugin share one classloader. AGP is only added when the app
// module is part of the build (see settings.gradle.kts).
buildscript {
    if (!providers.gradleProperty("coreOnly").isPresent) {
        repositories {
            google()
            mavenCentral()
        }
        dependencies {
            classpath(libs.android.gradle.plugin)
        }
    }
}

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
