plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Signing: a private release key can be supplied through environment variables (GitHub
// Actions secrets). Without them, the committed sideload key is used so every build, local or
// CI, has the same signature and installs as an update over the previous one.
val envKeystore: String? = System.getenv("PATHSCAN_KEYSTORE_FILE")

android {
    namespace = "com.pathscan.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.pathscan.app"
        minSdk = 26
        targetSdk = 36
        // Minutes since the Unix epoch: always increases, whether built locally or in CI, so any
        // newer build installs over an older one.
        versionCode = (System.currentTimeMillis() / 60_000L).toInt()
        versionName = "0.2.${System.getenv("GITHUB_RUN_NUMBER") ?: "local"}"
    }

    signingConfigs {
        create("sideload") {
            if (envKeystore != null) {
                storeFile = file(envKeystore)
                storePassword = System.getenv("PATHSCAN_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PATHSCAN_KEY_ALIAS")
                keyPassword = System.getenv("PATHSCAN_KEY_PASSWORD")
            } else {
                storeFile = file("sideload.keystore")
                storePassword = "pathscan-sideload"
                keyAlias = "pathscan"
                keyPassword = "pathscan-sideload"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideload")
        }
        debug {
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                test.systemProperty("robolectric.graphicsMode", "NATIVE")
                // Optional mirror for the Android system jars Robolectric downloads at runtime.
                System.getenv("ROBOLECTRIC_REPO")?.let { test.systemProperty("robolectric.dependency.repo.url", it) }
            }
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)

    // Screenshot rendering on the JVM (no emulator): ./gradlew :app:testDebugUnitTest
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
