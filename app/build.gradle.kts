import java.net.URI
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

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

val downloadSherpaAar by tasks.registering(DownloadVerifiedFileTask::class) {
    downloadUrl.set("https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar")
    expectedSha256.set("4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50")
    outputFile.set(sherpaAarFile)
}

tasks.named("preBuild") {
    dependsOn(downloadSherpaAar)
}

// ============================================================================
// Android Configuration (AGP 9.5 + Built-in Kotlin + Open-Core Flavors)
// ============================================================================
android {
    namespace = "org.localmic.app"
    compileSdk = 37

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
    implementation(files(sherpaAarFile)) {
        builtBy(downloadSherpaAar)
    }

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
