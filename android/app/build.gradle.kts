import com.android.build.api.artifact.SingleArtifact
import java.io.ByteArrayInputStream
import java.io.File
import javax.inject.Inject
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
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
    testOptions.unitTests.all {
        // Robolectric keeps both SDKs and every screenshot in one process, more than the default 512 MB holds.
        it.maxHeapSize = "1g"
        // Where generateUniffiBindings leaves the core built for this computer.
        it.systemProperty("jna.library.path", rootDir.resolve("../target/debug").path)
    }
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
         * user-configured encrypted sync. CAMERA is permitted strictly for scanning
         * a pairing QR code, and the app works without it. DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION
         * is AndroidX Core's signature-level self-permission for non-exported
         * broadcast receivers.
         */
        fun allowedPermissionsFor(applicationId: String): Set<String> = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.CAMERA",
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
                    <uses-permission android:name="android.permission.CAMERA" />
                    <uses-permission android:name="com.seton.app.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" />
                </manifest>
            """.trimIndent(),
            allowedPermissions = allowlist,
            contextLabel = "self-test-allowed",
        )

        // Negative cases: unapproved permissions in uses-permission and uses-permission-sdk-23 fail.
        val disallowedManifests = listOf(
            "android.permission.READ_CONTACTS" to """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.seton.app">
                    <uses-permission android:name="android.permission.READ_CONTACTS" />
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

abstract class GenerateUniffiBindingsTask : DefaultTask() {
    @get:Inject
    abstract val execOps: ExecOperations

    @get:Internal
    abstract val workspaceRoot: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustInputs: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val repoRoot = workspaceRoot.get().asFile
        val outDir = outputDir.get().asFile
        val cargoBinDir = File(System.getProperty("user.home"), ".cargo/bin")
        val cargoPath = RustToolchain.enrichedPath(cargoBinDir)
        val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val isMac = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)
        val cargoExe = RustToolchain.resolveExecutable("cargo", cargoBinDir, isWindows)

        // Build host cdylib + uniffi-bindgen in one Cargo invocation so dependencies compile once.
        execOps.exec {
            workingDir = repoRoot
            environment("PATH", cargoPath)
            commandLine(
                cargoExe,
                "build",
                "--locked",
                "-p",
                "seton-mobile",
                "--features",
                "bindgen",
                "--lib",
                "--bin",
                "uniffi-bindgen",
            )
        }

        val targetDebugDir = File(repoRoot, "target/debug")
        val bindgenBin = File(targetDebugDir, if (isWindows) "uniffi-bindgen.exe" else "uniffi-bindgen")
        val hostLib = File(
            targetDebugDir,
            when {
                isWindows -> "seton_mobile.dll"
                isMac -> "libseton_mobile.dylib"
                else -> "libseton_mobile.so"
            },
        )
        if (!bindgenBin.isFile) {
            throw GradleException("Expected uniffi-bindgen binary at ${bindgenBin.absolutePath}")
        }
        if (!hostLib.isFile) {
            throw GradleException("Expected host seton-mobile library at ${hostLib.absolutePath}")
        }

        outDir.deleteRecursively()
        outDir.mkdirs()

        execOps.exec {
            workingDir = repoRoot
            environment("PATH", cargoPath)
            commandLine(
                bindgenBin.absolutePath,
                "generate",
                "--language",
                "kotlin",
                "--no-format",
                "--out-dir",
                outDir.absolutePath,
                hostLib.absolutePath,
            )
        }
    }
}

abstract class CargoNdkBuildTask : DefaultTask() {
    @get:Inject
    abstract val execOps: ExecOperations

    @get:Internal
    abstract val workspaceRoot: DirectoryProperty

    @get:Internal
    abstract val sdkDirectory: DirectoryProperty

    @get:Internal
    abstract val envNdkHome: Property<String>

    @get:Internal
    abstract val envNdkRoot: Property<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val rustInputs: ConfigurableFileCollection

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val androidPlatform: Property<Int>

    @get:Input
    abstract val release: Property<Boolean>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun buildNativeLibs() {
        val selectedAbis = abis.get()
        if (selectedAbis.isEmpty()) {
            throw GradleException("seton.rustAbis must specify at least one Android ABI")
        }

        val repoRoot = workspaceRoot.get().asFile
        val outDir = outputDir.get().asFile
        val ndkHome = resolveNdkHome()
        val cargoBinDir = File(System.getProperty("user.home"), ".cargo/bin")
        val cargoPath = RustToolchain.enrichedPath(cargoBinDir)
        val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val cargoExe = RustToolchain.resolveExecutable("cargo", cargoBinDir, isWindows)

        outDir.deleteRecursively()
        outDir.mkdirs()

        val args = mutableListOf(cargoExe, "ndk")
        for (abi in selectedAbis) {
            args += listOf("-t", abi)
        }
        args += listOf("-P", androidPlatform.get().toString())
        args += listOf("-o", outDir.absolutePath)
        args += listOf("build", "--locked", "-p", "seton-mobile")
        if (release.get()) {
            args += "--release"
        }

        execOps.exec {
            workingDir = repoRoot
            environment("PATH", cargoPath)
            environment("ANDROID_NDK_HOME", ndkHome.absolutePath)
            commandLine(args)
        }
    }

    private fun resolveNdkHome(): File {
        val envCandidates = listOfNotNull(
            envNdkHome.orNull?.takeIf { it.isNotBlank() }?.let(::File),
            envNdkRoot.orNull?.takeIf { it.isNotBlank() }?.let(::File),
        )
        envCandidates.firstOrNull { it.isDirectory }?.let { return it }

        val sdkDir = sdkDirectory.orNull?.asFile
        if (sdkDir != null) {
            val pinned = File(sdkDir, "ndk/28.2.13676358")
            if (pinned.isDirectory) return pinned

            val ndkParent = File(sdkDir, "ndk")
            val latest = ndkParent.listFiles()
                ?.filter { it.isDirectory }
                ?.maxByOrNull { it.name }
            if (latest != null) return latest
        }

        throw GradleException(
            "Android NDK not found. Install NDK 28.2.13676358 in ANDROID_HOME/ndk or set ANDROID_NDK_HOME " +
                "(see docs/android-ndk-build.md)."
        )
    }
}

object RustToolchain {
    fun enrichedPath(cargoBinDir: File): String {
        val current = System.getenv("PATH").orEmpty()
        if (!cargoBinDir.isDirectory) return current
        val sep = File.pathSeparator
        val parts = current.split(sep).filter { it.isNotEmpty() }
        return if (cargoBinDir.absolutePath in parts) {
            current
        } else {
            (listOf(cargoBinDir.absolutePath) + parts).joinToString(sep)
        }
    }

    fun resolveExecutable(name: String, cargoBinDir: File, isWindows: Boolean): String {
        val fileName = if (isWindows) "$name.exe" else name
        val candidate = File(cargoBinDir, fileName)
        return if (candidate.isFile) candidate.absolutePath else fileName
    }
}

val rustWorkspaceRoot = rootProject.layout.projectDirectory.dir("..")
val rustInputFiles = files(
    rustWorkspaceRoot.file("Cargo.toml"),
    rustWorkspaceRoot.file("Cargo.lock"),
    rustWorkspaceRoot.file("crates/seton-core/Cargo.toml"),
    fileTree(rustWorkspaceRoot.dir("crates/seton-core/src")),
    fileTree(rustWorkspaceRoot.dir("crates/seton-core/migrations")),
    rustWorkspaceRoot.file("crates/seton-mobile/Cargo.toml"),
    fileTree(rustWorkspaceRoot.dir("crates/seton-mobile/src")),
)

abstract class SyncGeneratedDirectoryTask : DefaultTask() {
    @get:Inject
    abstract val fsOps: FileSystemOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun sync() {
        fsOps.sync {
            from(sourceDir)
            into(outputDir)
        }
    }
}

val generateUniffiBindings = tasks.register<GenerateUniffiBindingsTask>("generateUniffiBindings") {
    group = "build"
    description = "Generates Kotlin UniFFI bindings for crates/seton-mobile into build/generated/source/uniffi."
    workspaceRoot.set(rustWorkspaceRoot)
    rustInputs.from(rustInputFiles)
    outputDir.set(layout.buildDirectory.dir("generated/source/uniffi"))
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val syncUniffiTask = tasks.register<SyncGeneratedDirectoryTask>("sync${capName}UniffiBindings") {
            group = "build"
            description = "Wires generated UniFFI Kotlin bindings into the ${variant.name} variant source set."
            sourceDir.set(generateUniffiBindings.flatMap { it.outputDir })
        }
        variant.sources.kotlin?.addGeneratedSourceDirectory(syncUniffiTask, SyncGeneratedDirectoryTask::outputDir)
        val isRelease = variant.buildType == "release"
        val defaultAbis = if (isRelease) {
            listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        } else {
            listOf("arm64-v8a")
        }
        val configuredAbis = providers.gradleProperty("seton.rustAbis")
            .map { raw -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() } }
            .orElse(defaultAbis)

        val cargoNdkTask = tasks.register<CargoNdkBuildTask>("build${capName}RustNativeLibs") {
            group = "build"
            description = "Cross-compiles crates/seton-mobile for ${variant.name} Android ABIs using cargo-ndk."
            workspaceRoot.set(rustWorkspaceRoot)
            sdkDirectory.set(androidComponents.sdkComponents.sdkDirectory)
            envNdkHome.set(providers.environmentVariable("ANDROID_NDK_HOME"))
            envNdkRoot.set(providers.environmentVariable("ANDROID_NDK_ROOT"))
            rustInputs.from(rustInputFiles)
            abis.set(configuredAbis)
            androidPlatform.set(29)
            release.set(isRelease)
            outputDir.set(layout.buildDirectory.dir("generated/jniLibs/${variant.name}"))
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoNdkTask, CargoNdkBuildTask::outputDir)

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
    implementation(libs.androidx.work.runtime.ktx)
    // Reads pairing QR codes on the phone: CameraX for frames, ZXing to decode them (both Apache 2.0).
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.compose)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.zxing.core)
    implementation(libs.kotlinx.coroutines.android)
    // UniFFI's Kotlin bindings call Rust through JNA; the AAR carries its native libraries.
    implementation(libs.jna) { artifact { type = "aar" } }
    // 100% FOSS offline OCR (Apache 2.0, wraps Tesseract + Leptonica; no Google ML Kit).
    implementation(libs.tesseract4android)
    // Parses Markdown for read mode (BSD-2-Clause, plain Java).
    implementation(libs.commonmark)
    implementation(libs.commonmark.autolink)
    implementation(libs.commonmark.strikethrough)
    implementation(libs.commonmark.task.list.items)

    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.junit)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.robolectric)
    // The AAR has no desktop natives, so tests that call the real core need JNA's JAR.
    testImplementation(libs.jna)
}
