plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.seton.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.seton.app"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // The ABIs seton-core is built for (docs/android-ndk-build.md).
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }

    // F-Droid rejects the dependency blob AGP encrypts with a Google key.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

// Seton ships on F-Droid: fail the build if a proprietary Google library
// arrives, directly or transitively.
val proprietaryGroups = listOf("com.google.mlkit", "com.google.android.gms", "com.google.firebase")
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (proprietaryGroups.any { requested.group == it || requested.group.startsWith("$it.") }) {
            throw GradleException("Proprietary dependency not allowed: ${requested.group}:${requested.name}")
        }
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.coroutines.android)
    // UniFFI's Kotlin bindings call Rust through JNA; the AAR carries its native libraries.
    implementation(libs.jna) { artifact { type = "aar" } }

    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.robolectric)
}
