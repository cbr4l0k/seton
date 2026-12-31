import com.android.build.api.artifact.SingleArtifact
import java.io.ByteArrayInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element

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
        if (VerifyFossComplianceTask.isProprietaryGroup(requested.group, proprietaryGroups)) {
            throw GradleException("Proprietary dependency not allowed: ${requested.group}:${requested.name}")
        }
    }
}

abstract class VerifyFossComplianceTask : DefaultTask() {
    @get:Input
    abstract val variantName: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:Input
    abstract val allowedPermissions: SetProperty<String>

    @get:Input
    abstract val bannedDependencyGroups: ListProperty<String>

    @get:Input
    abstract val resolvedDependencies: ListProperty<String>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val manifestFile = mergedManifest.get().asFile
        val permissions = validateManifestPermissions(
            manifestXml = manifestFile.readText(),
            allowedPermissions = allowedPermissions.get(),
            contextLabel = "${variantName.get()} merged manifest (${manifestFile.name})",
        )
        val dependencies = resolvedDependencies.get()
        validateRuntimeDependencies(
            coordinates = dependencies,
            bannedGroups = bannedDependencyGroups.get(),
            contextLabel = "${variantName.get()} runtime classpath",
        )
        reportFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(
                buildString {
                    appendLine("variant=${variantName.get()}")
                    appendLine("permissions=${permissions.joinToString(",")}")
                    appendLine("runtime_dependencies=${dependencies.size}")
                }
            )
        }
    }

    companion object {
        private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

        /**
         * Explicit Android manifest permission allowlist for Seton.
         *
         * INTERNET and ACCESS_NETWORK_STATE are permitted strictly for optional
         * user-configured encrypted sync. DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
         * is AndroidX Core's signature-level self-permission for non-exported
         * broadcast receivers.
         */
        fun allowedPermissionsFor(applicationId: String): Set<String> = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "$applicationId.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        )

        fun isProprietaryGroup(group: String, bannedGroups: List<String>): Boolean =
            bannedGroups.any { banned -> group == banned || group.startsWith("$banned.") }

        fun collectModuleCoordinates(root: ResolvedComponentResult): List<String> {
            val visited = HashSet<Any>()
            val queue = ArrayDeque<ResolvedComponentResult>()
            val coordinates = sortedSetOf<String>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val component = queue.removeFirst()
                if (!visited.add(component.id)) continue
                val id = component.id
                if (id is ModuleComponentIdentifier) {
                    coordinates.add("${id.group}:${id.module}:${id.version}")
                }
                for (dep in component.dependencies) {
                    if (dep is ResolvedDependencyResult) {
                        queue.add(dep.selected)
                    }
                }
            }
            return coordinates.toList()
        }

        fun validateManifestPermissions(
            manifestXml: String,
            allowedPermissions: Set<String>,
            contextLabel: String,
        ): List<String> {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val document = factory.newDocumentBuilder()
                .parse(ByteArrayInputStream(manifestXml.toByteArray(Charsets.UTF_8)))

            val found = mutableListOf<String>()
            for (tag in listOf("uses-permission", "uses-permission-sdk-23")) {
                val nodes = document.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val element = nodes.item(i) as? Element ?: continue
                    val name = element.getAttributeNS(ANDROID_NS, "name")
                        .ifEmpty { element.getAttribute("android:name") }
                    found.add(name)
                }
            }

            val disallowed = found.filter { it.isBlank() || it !in allowedPermissions }.distinct()
            if (disallowed.isNotEmpty()) {
                throw GradleException(
                    "Disallowed manifest permission(s) in $contextLabel: " +
                        "${disallowed.joinToString(", ")}. " +
                        "Allowed: ${allowedPermissions.sorted().joinToString(", ")}"
                )
            }
            return found.distinct().sorted()
        }

        fun validateRuntimeDependencies(
            coordinates: List<String>,
            bannedGroups: List<String>,
            contextLabel: String,
        ) {
            val disallowed = coordinates.filter { coord ->
                val group = coord.substringBefore(':')
                isProprietaryGroup(group, bannedGroups)
            }
            if (disallowed.isNotEmpty()) {
                throw GradleException(
                    "Proprietary artifact(s) not allowed in $contextLabel: " +
                        disallowed.joinToString(", ")
                )
            }
        }
    }
}

abstract class VerifyFossChecksSelfTestTask : DefaultTask() {
    @get:Input
    abstract val bannedDependencyGroups: ListProperty<String>

    @get:OutputFile
    abstract val reportFile: RegularFileProperty

    @TaskAction
    fun runSelfTest() {
        val allowlist = VerifyFossComplianceTask.allowedPermissionsFor("com.seton.app")
        val banned = bannedDependencyGroups.get()

        // Positive case: allowlisted permissions pass.
        VerifyFossComplianceTask.validateManifestPermissions(
            manifestXml = """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.seton.app">
                    <uses-permission android:name="android.permission.INTERNET" />
                    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
                    <uses-permission android:name="com.seton.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" />
                </manifest>
            """.trimIndent(),
            allowedPermissions = allowlist,
            contextLabel = "self-test-allowed",
        )

        // Negative cases: unapproved permissions in uses-permission and uses-permission-sdk-23 fail.
        val disallowedManifests = listOf(
            "android.permission.CAMERA" to """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.seton.app">
                    <uses-permission android:name="android.permission.CAMERA" />
                </manifest>
            """.trimIndent(),
            "android.permission.ACCESS_FINE_LOCATION" to """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.seton.app">
                    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
                </manifest>
            """.trimIndent(),
            "android.permission.RECORD_AUDIO" to """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.seton.app">
                    <uses-permission-sdk-23 android:name="android.permission.RECORD_AUDIO" />
                </manifest>
            """.trimIndent(),
        )
        for ((expectedPerm, xml) in disallowedManifests) {
            expectFailure(expectedPerm) {
                VerifyFossComplianceTask.validateManifestPermissions(xml, allowlist, "self-test")
            }
        }

        // Positive case: clean FOSS dependencies pass.
        VerifyFossComplianceTask.validateRuntimeDependencies(
            coordinates = listOf(
                "androidx.core:core-ktx:1.15.0",
                "net.java.dev.jna:jna:5.19.1",
            ),
            bannedGroups = banned,
            contextLabel = "self-test-clean",
        )

        // Negative cases: proprietary Google artifacts (including subgroups) fail.
        val disallowedArtifacts = listOf(
            "com.google.mlkit:barcode-scanning:17.3.0",
            "com.google.android.gms:play-services-base:18.5.0",
            "com.google.firebase:firebase-analytics:22.0.0",
            "com.google.firebase.appcheck:core:1.0.0",
        )
        for (artifact in disallowedArtifacts) {
            expectFailure(artifact) {
                VerifyFossComplianceTask.validateRuntimeDependencies(
                    coordinates = listOf("androidx.core:core-ktx:1.15.0", artifact),
                    bannedGroups = banned,
                    contextLabel = "self-test",
                )
            }
        }

        reportFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText("self-test passed\n")
        }
    }

    private fun expectFailure(expectedFragment: String, block: () -> Unit) {
        val error = try {
            block()
            null
        } catch (e: GradleException) {
            e
        }
        if (error == null) {
            throw GradleException("Expected FOSS check failure for '$expectedFragment', but it passed")
        }
        if (expectedFragment !in (error.message ?: "")) {
            throw GradleException(
                "Expected FOSS check error to mention '$expectedFragment', got: ${error.message}"
            )
        }
    }
}

val verifyFossChecksSelfTest = tasks.register<VerifyFossChecksSelfTestTask>("verifyFossChecksSelfTest") {
    group = "verification"
    description = "Verifies that the FOSS manifest allowlist and dependency ban checks reject disallowed inputs."
    bannedDependencyGroups.set(proprietaryGroups)
    reportFile.set(layout.buildDirectory.file("reports/foss/self-test.txt"))
}

tasks.named("check") {
    dependsOn(verifyFossChecksSelfTest)
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val verifyVariantTask = tasks.register<VerifyFossComplianceTask>("verify${capName}FossCompliance") {
            group = "verification"
            description = "Verifies ${variant.name} merged manifest permissions and runtime classpath for F-Droid FOSS compliance."
            variantName.set(variant.name)
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
            allowedPermissions.set(
                variant.applicationId.map { appId ->
                    VerifyFossComplianceTask.allowedPermissionsFor(appId)
                }
            )
            bannedDependencyGroups.set(proprietaryGroups)
            resolvedDependencies.set(
                variant.runtimeConfiguration.incoming.resolutionResult.rootComponent.map { root ->
                    VerifyFossComplianceTask.collectModuleCoordinates(root)
                }
            )
            reportFile.set(layout.buildDirectory.file("reports/foss/${variant.name}-compliance.txt"))
        }
        tasks.named("check") {
            dependsOn(verifyVariantTask)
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
