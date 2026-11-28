import java.net.URI
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.register
import org.gradle.process.ExecOperations
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

// ============================================================================
// Deterministic, SHA-256 Verified Prebuilt sherpa-onnx AAR Downloader
// ============================================================================
@CacheableTask
abstract class DownloadVerifiedFileTask : DefaultTask() {
    @get:Input
    abstract val downloadUrl: Property<String>

    @get:Input
    abstract val expectedSha256: Property<String>

    @get:OutputFile
    abstract val outputFile: RegularFileProperty

    @TaskAction
    fun downloadAndVerify() {
        val target = outputFile.get().asFile
        if (target.exists() && sha256(target).equals(expectedSha256.get(), ignoreCase = true)) {
            logger.lifecycle("Verified cached ${target.name}")
            return
        }
        target.parentFile.mkdirs()
        val tempFile = File(target.parentFile, "${target.name}.tmp")
        logger.lifecycle("Downloading ${downloadUrl.get()} ...")
        URI.create(downloadUrl.get()).toURL().openStream().use { input ->
            tempFile.outputStream().use { output -> input.copyTo(output) }
        }
        val actualHash = sha256(tempFile)
        check(actualHash.equals(expectedSha256.get(), ignoreCase = true)) {
            tempFile.delete()
            "SHA-256 mismatch for ${target.name}! Expected ${expectedSha256.get()}, got $actualHash"
        }
        if (target.exists()) target.delete()
        check(tempFile.renameTo(target)) { "Failed to move ${tempFile.absolutePath} to ${target.absolutePath}" }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var read = stream.read(buffer)
            while (read >= 0) {
                if (read > 0) digest.update(buffer, 0, read)
                read = stream.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

val sherpaVersion = "2.0.3"
val sherpaAarFile = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaVersion.aar")

val downloadSherpaAar = tasks.register<DownloadVerifiedFileTask>("downloadSherpaAar") {
    downloadUrl.set("https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar")
    expectedSha256.set("4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50")
    outputFile.set(sherpaAarFile)
}

abstract class DownloadBundledModelsTask @Inject constructor(
    private val execOperations: ExecOperations,
) : DefaultTask() {
    @get:Input
    abstract val sileroUrl: Property<String>

    @get:Input
    abstract val sileroSha256: Property<String>

    @get:Input
    abstract val moonshineArchiveUrl: Property<String>

    @get:Input
    abstract val moonshineArchiveSha256: Property<String>

    @get:OutputDirectory
    abstract val modelsAssetsDir: DirectoryProperty

    @TaskAction
    fun ensureBundledModels() {
        val rootDir = modelsAssetsDir.get().asFile
        rootDir.mkdirs()

        val sileroTarget = File(rootDir, "silero_vad.onnx")
        if (!sileroTarget.exists() || !sha256(sileroTarget).equals(sileroSha256.get(), ignoreCase = true)) {
            val tmp = File(rootDir, "silero_vad.onnx.tmp")
            logger.lifecycle("Downloading ${sileroUrl.get()} ...")
            URI.create(sileroUrl.get()).toURL().openStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            val actual = sha256(tmp)
            check(actual.equals(sileroSha256.get(), ignoreCase = true)) {
                tmp.delete()
                "SHA-256 mismatch for silero_vad.onnx! Expected ${sileroSha256.get()}, got $actual"
            }
            if (sileroTarget.exists()) sileroTarget.delete()
            check(tmp.renameTo(sileroTarget)) { "Failed to move ${tmp.absolutePath} to ${sileroTarget.absolutePath}" }
        }

        val moonshineDir = File(rootDir, "sherpa-onnx-moonshine-tiny-en-int8")
        val requiredFiles = mapOf(
            "preprocess.onnx" to "f33addce61a143460fe753b5ee5b7db255e5140b5b779c065b94f6c83ff0bf4e",
            "encode.int8.onnx" to "8774dfba578de027ec6595c2c654a0836434489bc963a0db124a7f181f571acb",
            "uncached_decode.int8.onnx" to "216737000dd5881a17aa043f6bbd286add33e4c3b0ae257153e2ec15438bdc41",
            "cached_decode.int8.onnx" to "2aff28bba6a03d8dcf5c9feac45462629bae37317442299f28115ad09da773f6",
            "tokens.txt" to "1165c2aeb9f72f457a83be2d459a09054f27490acd9b41bd43794dfd25e296ea",
        )
        val moonshineReady = requiredFiles.all { (name, expected) ->
            val file = File(moonshineDir, name)
            file.exists() && sha256(file).equals(expected, ignoreCase = true)
        }
        if (!moonshineReady) {
            val archiveTmp = File(temporaryDir, "sherpa-onnx-moonshine-tiny-en-int8.tar.bz2")
            temporaryDir.mkdirs()
            logger.lifecycle("Downloading ${moonshineArchiveUrl.get()} ...")
            URI.create(moonshineArchiveUrl.get()).toURL().openStream().use { input ->
                archiveTmp.outputStream().use { output -> input.copyTo(output) }
            }
            val actualArchiveHash = sha256(archiveTmp)
            check(actualArchiveHash.equals(moonshineArchiveSha256.get(), ignoreCase = true)) {
                archiveTmp.delete()
                "SHA-256 mismatch for moonshine archive! Expected ${moonshineArchiveSha256.get()}, got $actualArchiveHash"
            }
            val unpackTmp = File(temporaryDir, "unpack")
            unpackTmp.deleteRecursively()
            unpackTmp.mkdirs()
            execOperations.exec {
                commandLine("tar", "-xjf", archiveTmp.absolutePath, "-C", unpackTmp.absolutePath)
            }
            val unpackedModelDir = File(unpackTmp, "sherpa-onnx-moonshine-tiny-en-int8")
            moonshineDir.deleteRecursively()
            moonshineDir.mkdirs()
            for (name in (requiredFiles.keys + "LICENSE")) {
                val src = File(unpackedModelDir, name)
                if (src.exists()) {
                    src.copyTo(File(moonshineDir, name), overwrite = true)
                }
            }
            unpackTmp.deleteRecursively()
            archiveTmp.delete()
        }

        val manifestJson = """
            {
              "bundleVersion": "1",
              "sileroVadSha256": "${sileroSha256.get()}",
              "moonshineTinyId": "sherpa-onnx-moonshine-tiny-en-int8",
              "moonshineTinyArchiveSha256": "${moonshineArchiveSha256.get()}"
            }
        """.trimIndent() + "\n"
        val manifestFile = File(rootDir, "bundle_manifest.json")
        if (!manifestFile.exists() || manifestFile.readText() != manifestJson) {
            manifestFile.writeText(manifestJson)
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var read = stream.read(buffer)
            while (read >= 0) {
                if (read > 0) digest.update(buffer, 0, read)
                read = stream.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

val downloadBundledModels = tasks.register<DownloadBundledModelsTask>("downloadBundledModels") {
    sileroUrl.set("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx")
    sileroSha256.set("9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6")
    moonshineArchiveUrl.set("https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2")
    moonshineArchiveSha256.set("d5fe6ec4334fef36255b2a4010412cad4c007e33103fec62fb5d17cad88086f2")
    modelsAssetsDir.set(layout.projectDirectory.dir("src/main/assets/models"))
}

tasks.named("preBuild") {
    dependsOn(downloadSherpaAar, downloadBundledModels)
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(downloadBundledModels)
}

// ============================================================================
// Optional Release Signing (reads untracked play-signing.properties or env vars;
// stays graceful when absent so F-Droid / FOSS CI can build unsigned APKs)
// ============================================================================
val releaseSigningProps = Properties().apply {
    val propsFile = rootProject.file("play-signing.properties")
    if (propsFile.isFile) {
        propsFile.inputStream().use { load(it) }
    }
}

fun signingValue(propKey: String, envKey: String): String? =
    releaseSigningProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }

val configuredKeystorePath = signingValue("storeFile", "LOCALMIC_KEYSTORE_FILE")
val configuredStorePassword = signingValue("storePassword", "LOCALMIC_KEYSTORE_PASSWORD")
val configuredKeyAlias = signingValue("keyAlias", "LOCALMIC_KEY_ALIAS")
val configuredKeyPassword = signingValue("keyPassword", "LOCALMIC_KEY_PASSWORD")
val hasReleaseSigning = listOf(
    configuredKeystorePath,
    configuredStorePassword,
    configuredKeyAlias,
    configuredKeyPassword,
).all { !it.isNullOrBlank() } && rootProject.file(configuredKeystorePath!!).isFile

// ============================================================================
// Android Configuration (AGP 9.5 + Built-in Kotlin + Open-Core Flavors)
// ============================================================================
android {
    namespace = "org.localmic.app"
    compileSdk = 37

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = rootProject.file(configuredKeystorePath!!)
                storePassword = configuredStorePassword
                keyAlias = configuredKeyAlias
                keyPassword = configuredKeyPassword
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    defaultConfig {
        applicationId = "org.localmic.app"
        minSdk = 33
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Keep APK lean; Pixel Tensor (arm64-v8a) + Desktop Emulator (x86_64)
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    // Prevent asset compression on bundled ONNX models so mmap / direct extraction works fast
    androidResources {
        noCompress += listOf("onnx", "ort", "bin", "txt")
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("oss") {
            dimension = "distribution"
            applicationIdSuffix = ".oss"
            versionNameSuffix = "-oss"
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"OSS\"")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("String", "DISTRIBUTION_CHANNEL", "\"PLAY\"")
        }
    }

    // Omit Google's encrypted dependency metadata block on FOSS builds (required by F-Droid)
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

dependencies {
    // Local prebuilt sherpa-onnx AAR (NEVER add com.microsoft.onnxruntime alongside this!)
    implementation(files(sherpaAarFile) {
        builtBy(downloadSherpaAar)
    })

    // Core & Lifecycle
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.datastore.preferences)

    // Compose UI (Blueprint System)
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Room SQLite + FTS4
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // WorkManager
    implementation(libs.androidx.work.runtime.ktx)

    // Media3 ExoPlayer (Pro Audio Vault inline scrubber)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.common)

    // Coroutines, Serialization & OkHttp
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    // Play Store Billing v9 — STRICTLY isolated to the `play` flavor
    "playImplementation"(libs.google.play.billing.ktx)

    // Unit & Instrumentation Tests
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.room.testing)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
