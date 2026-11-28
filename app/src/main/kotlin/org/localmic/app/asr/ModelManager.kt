package org.localmic.app.asr

import android.content.Context
import android.os.Debug
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.localmic.app.audio.AudioChunkDecoder

@Serializable
data class BundledAssetManifest(
    val bundleVersion: String = "1",
    val sileroVadSha256: String = "",
    val moonshineTinyId: String = ModelManager.MODEL_MOONSHINE_TINY_EN,
    val moonshineTinyArchiveSha256: String = "",
)

@Serializable
private data class InstalledModelStamp(
    val modelId: String,
    val versionHash: String,
    val files: Map<String, String>,
)

data class AsrModelDescriptor(
    val id: String,
    val displayName: String,
    val architecture: AsrModelArchitecture,
    val bundledInAssets: Boolean,
    val approximateSizeMb: Int,
    val downloadUrl: String? = null,
    val expectedArchiveSha256: String? = null,
    val requiredFiles: List<String>,
)

data class ModelBenchmarkEntry(
    val modelId: String,
    val modelName: String,
    val audioDurationSeconds: Float,
    val decodeWallTimeMs: Long,
    val rtf: Float,
    val nativeHeapDeltaMb: Float,
    val transcriptText: String,
)

data class ModelInstallStatus(
    val descriptor: AsrModelDescriptor,
    val isInstalled: Boolean,
    val directory: File,
    val bytesOnDisk: Long,
)

class ModelManager(
    context: Context,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val rootModelsDir: File = File(context.filesDir, MODELS_DIR_NAME),
) {
    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    suspend fun ensureBundledModelsExtracted(): ExtractedCoreModels = withContext(Dispatchers.IO) {
        rootModelsDir.mkdirs()
        val manifest = readBundledManifestOrDefault()
        val sileroFile = ensureSileroVadExtracted(manifest)
        val moonshineDir = ensureBundledDirectoryModelExtracted(
            modelId = MODEL_MOONSHINE_TINY_EN,
            assetSubdir = "$ASSETS_MODELS_PREFIX/$MODEL_MOONSHINE_TINY_EN",
            requiredFiles = MOONSHINE_V1_REQUIRED_FILES,
            declaredVersionHash = manifest.moonshineTinyArchiveSha256.ifBlank { manifest.bundleVersion },
        )
        ExtractedCoreModels(
            sileroVadFile = sileroFile,
            moonshineTinyDir = moonshineDir,
        )
    }

    suspend fun ensureSileroVadExtracted(): File = withContext(Dispatchers.IO) {
        rootModelsDir.mkdirs()
        ensureSileroVadExtracted(readBundledManifestOrDefault())
    }

    suspend fun ensureMoonshineTinyExtracted(): File = withContext(Dispatchers.IO) {
        rootModelsDir.mkdirs()
        val manifest = readBundledManifestOrDefault()
        ensureBundledDirectoryModelExtracted(
            modelId = MODEL_MOONSHINE_TINY_EN,
            assetSubdir = "$ASSETS_MODELS_PREFIX/$MODEL_MOONSHINE_TINY_EN",
            requiredFiles = MOONSHINE_V1_REQUIRED_FILES,
            declaredVersionHash = manifest.moonshineTinyArchiveSha256.ifBlank { manifest.bundleVersion },
        )
    }

    fun getModelDirectory(modelId: String): File = File(rootModelsDir, modelId)

    fun getSileroVadFile(): File = File(rootModelsDir, SILERO_VAD_FILENAME)

    fun isModelInstalled(modelId: String): Boolean {
        val descriptor = CATALOG_BY_ID[modelId] ?: return false
        val dir = getModelDirectory(modelId)
        return descriptor.requiredFiles.all { relative ->
            val f = File(dir, relative)
            f.isFile && f.length() > 0L
        }
    }

    fun listModelsStatus(): List<ModelInstallStatus> {
        return CATALOG.map { descriptor ->
            val dir = getModelDirectory(descriptor.id)
            val installed = isModelInstalled(descriptor.id)
            val bytes = if (installed) computeDirectoryBytes(dir) else 0L
            ModelInstallStatus(
                descriptor = descriptor,
                isInstalled = installed,
                directory = dir,
                bytesOnDisk = bytes,
            )
        }
    }

    /**
     * Resumable HTTP Range download + SHA-256 verification + `.tar.bz2` extraction for on-demand models.
     */
    suspend fun downloadAndInstallModel(
        modelId: String,
        onProgress: (Float) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val descriptor = requireNotNull(CATALOG_BY_ID[modelId]) { "Unknown modelId: $modelId" }
        if (descriptor.bundledInAssets) {
            return@withContext ensureMoonshineTinyExtracted()
        }
        val url = requireNotNull(descriptor.downloadUrl) { "Model $modelId has no downloadUrl" }
        val expectedSha = requireNotNull(descriptor.expectedArchiveSha256) { "Model $modelId missing SHA-256" }

        rootModelsDir.mkdirs()
        val downloadsDir = File(rootModelsDir, ".downloads").apply { mkdirs() }
        val partFile = File(downloadsDir, "$modelId.tar.bz2.part")

        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        val requestBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 416) {
                error("Download failed for $modelId: HTTP ${response.code}")
            }
            val body = response.body
            if (response.code == 200) {
                // Server ignored Range or fresh download
                existingBytes = 0L
                if (partFile.exists()) partFile.delete()
            }
            if (response.code != 416) {
                val remainingLength = body.contentLength()
                val totalExpected = if (remainingLength > 0L) existingBytes + remainingLength else -1L
                FileOutputStream(partFile, response.code == 206).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray( IO_BUFFER_BYTES )
                        var downloaded = existingBytes
                        var read = input.read(buf)
                        while (read >= 0) {
                            if (read > 0) {
                                out.write(buf, 0, read)
                                downloaded += read
                                if (totalExpected > 0L) {
                                    val fraction = (downloaded.toFloat() / totalExpected.toFloat())
                                        .coerceIn(0f, 1f)
                                    _downloadProgress.update { it + (modelId to fraction) }
                                    onProgress(fraction)
                                }
                            }
                            read = input.read(buf)
                        }
                        out.fd.sync()
                    }
                }
            }
        }

        val actualSha = sha256File(partFile)
        if (!actualSha.equals(expectedSha, ignoreCase = true)) {
            partFile.delete()
            _downloadProgress.update { it - modelId }
            error("SHA-256 mismatch for $modelId! Expected $expectedSha, got $actualSha")
        }

        val stagingDir = File(downloadsDir, "${modelId}_unpack").apply {
            deleteRecursively()
            mkdirs()
        }
        extractTarBz2(partFile, stagingDir)

        val unpackedSubdir = File(stagingDir, modelId).takeIf { it.isDirectory } ?: stagingDir
        for (req in descriptor.requiredFiles) {
            val candidate = File(unpackedSubdir, req)
            check(candidate.isFile && candidate.length() > 0L) {
                "Extracted archive for $modelId missing required file $req"
            }
        }

        val targetDir = getModelDirectory(modelId)
        targetDir.deleteRecursively()
        if (!unpackedSubdir.renameTo(targetDir)) {
            unpackedSubdir.copyRecursively(targetDir, overwrite = true)
        }
        stagingDir.deleteRecursively()
        partFile.delete()

        writeStamp(
            directory = targetDir,
            stamp = InstalledModelStamp(
                modelId = modelId,
                versionHash = expectedSha,
                files = descriptor.requiredFiles.associateWith { sha256File(File(targetDir, it)) },
            ),
        )
        _downloadProgress.update { it + (modelId to 1.0f) }
        onProgress(1.0f)
        targetDir
    }

    /**
     * Runs a sequential benchmark across all installed models (or a supplied subset) via [AsrEngineActor].
     */
    suspend fun runBenchmark(
        pcm16k: FloatArray,
        engineActor: AsrEngineActor,
        modelIds: List<String> = listModelsStatus().filter { it.isInstalled }.map { it.descriptor.id },
    ): List<ModelBenchmarkEntry> = withContext(Dispatchers.Default) {
        val durationSeconds = (pcm16k.size.toFloat() / SAMPLE_RATE_HZ.toFloat()).coerceAtLeast(0.001f)
        val results = ArrayList<ModelBenchmarkEntry>(modelIds.size)

        for (modelId in modelIds) {
            val descriptor = CATALOG_BY_ID[modelId] ?: continue
            if (!isModelInstalled(modelId)) continue

            val heapBeforeBytes = runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(0L)
            val spec = buildRecognizerModelSpec(modelId)
            val transcriptResult = engineActor.transcribeWithModel(spec, pcm16k)
            val heapAfterBytes = runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(heapBeforeBytes)
            val heapDeltaMb = (heapAfterBytes - heapBeforeBytes).toFloat() / BYTES_PER_MB

            results += ModelBenchmarkEntry(
                modelId = modelId,
                modelName = descriptor.displayName,
                audioDurationSeconds = durationSeconds,
                decodeWallTimeMs = transcriptResult.inferenceMs,
                rtf = transcriptResult.rtf,
                nativeHeapDeltaMb = heapDeltaMb,
                transcriptText = transcriptResult.text,
            )
        }
        results
    }

    /**
     * Copies bundled `samples/calibration_speech_5s.wav` into `cacheDir` (via `assets.open`
     * so compressed or uncompressed APK assets work identically) and decodes to `16kHz` mono PCM.
     */
    suspend fun loadCalibrationSamplePcm16k(
        decoder: AudioChunkDecoder = AudioChunkDecoder(),
    ): FloatArray = withContext(Dispatchers.IO) {
        val cachedWav = File(appContext.cacheDir, CALIBRATION_SAMPLE_CACHE_FILENAME)
        if (!cachedWav.isFile || cachedWav.length() <= 0L) {
            copyAssetAtomically(
                assetPath = CALIBRATION_SAMPLE_ASSET_PATH,
                targetFile = cachedWav,
            )
        }
        decoder.decodeFile(cachedWav)
    }

    fun buildRecognizerModelSpec(
        modelId: String = MODEL_MOONSHINE_TINY_EN,
        numThreads: Int = DEFAULT_ASR_THREADS,
    ): SherpaModelSpec {
        val descriptor = requireNotNull(CATALOG_BY_ID[modelId]) { "Unsupported ASR modelId: $modelId" }
        val dir = getModelDirectory(modelId)
        return when (descriptor.architecture) {
            AsrModelArchitecture.MOONSHINE -> SherpaModelSpec.Moonshine(
                modelId = descriptor.id,
                preprocessorPath = File(dir, "preprocess.onnx").absolutePath,
                encoderPath = File(dir, "encode.int8.onnx").absolutePath,
                uncachedDecoderPath = File(dir, "uncached_decode.int8.onnx").absolutePath,
                cachedDecoderPath = File(dir, "cached_decode.int8.onnx").absolutePath,
                tokensPath = File(dir, "tokens.txt").absolutePath,
                numThreads = numThreads,
            )

            AsrModelArchitecture.NEMO_TRANSDUCER -> SherpaModelSpec.NemoTransducer(
                modelId = descriptor.id,
                encoderPath = File(dir, "encoder.int8.onnx").absolutePath,
                decoderPath = File(dir, "decoder.int8.onnx").absolutePath,
                joinerPath = File(dir, "joiner.int8.onnx").absolutePath,
                tokensPath = File(dir, "tokens.txt").absolutePath,
                numThreads = numThreads,
            )
        }
    }

    private fun readBundledManifestOrDefault(): BundledAssetManifest {
        return runCatching {
            appContext.assets.open("$ASSETS_MODELS_PREFIX/$BUNDLE_MANIFEST_FILENAME").use { stream ->
                val raw = stream.bufferedReader().readText()
                json.decodeFromString(BundledAssetManifest.serializer(), raw)
            }
        }.getOrElse {
            BundledAssetManifest(
                bundleVersion = "1",
                sileroVadSha256 = EXPECTED_SILERO_VAD_SHA256,
                moonshineTinyId = MODEL_MOONSHINE_TINY_EN,
                moonshineTinyArchiveSha256 = EXPECTED_MOONSHINE_TINY_ARCHIVE_SHA256,
            )
        }
    }

    private fun ensureSileroVadExtracted(manifest: BundledAssetManifest): File {
        val target = getSileroVadFile()
        val stampFile = File(rootModelsDir, ".silero_vad.stamp.json")
        val assetHash = computeAssetSha256("$ASSETS_MODELS_PREFIX/$SILERO_VAD_FILENAME")
        val versionHash = manifest.sileroVadSha256.ifBlank { assetHash }

        if (target.isFile && target.length() > 0L && stampFile.isFile) {
            val stamp = readStampOrNull(stampFile)
            if (stamp != null &&
                stamp.versionHash.equals(versionHash, ignoreCase = true) &&
                stamp.files[SILERO_VAD_FILENAME]?.equals(assetHash, ignoreCase = true) == true
            ) {
                return target
            }
        }

        val writtenSha = copyAssetAtomically(
            assetPath = "$ASSETS_MODELS_PREFIX/$SILERO_VAD_FILENAME",
            targetFile = target,
        )
        val stamp = InstalledModelStamp(
            modelId = SILERO_VAD_FILENAME,
            versionHash = versionHash,
            files = mapOf(SILERO_VAD_FILENAME to writtenSha),
        )
        stampFile.writeText(json.encodeToString(InstalledModelStamp.serializer(), stamp))
        return target
    }

    private fun ensureBundledDirectoryModelExtracted(
        modelId: String,
        assetSubdir: String,
        requiredFiles: List<String>,
        declaredVersionHash: String,
    ): File {
        val targetDir = getModelDirectory(modelId)
        val stampFile = File(targetDir, STAMP_FILENAME)

        val existingStamp = readStampOrNull(stampFile)
        val allFilesPresent = requiredFiles.all { name ->
            val f = File(targetDir, name)
            f.isFile && f.length() > 0L
        }
        if (existingStamp != null &&
            existingStamp.modelId == modelId &&
            existingStamp.versionHash.equals(declaredVersionHash, ignoreCase = true) &&
            allFilesPresent
        ) {
            return targetDir
        }

        targetDir.mkdirs()
        val fileHashes = LinkedHashMap<String, String>(requiredFiles.size)
        for (fileName in requiredFiles) {
            val sha = copyAssetAtomically(
                assetPath = "$assetSubdir/$fileName",
                targetFile = File(targetDir, fileName),
            )
            fileHashes[fileName] = sha
        }
        // Best-effort LICENSE copy if present
        runCatching {
            copyAssetAtomically(
                assetPath = "$assetSubdir/LICENSE",
                targetFile = File(targetDir, "LICENSE"),
            )
        }
        writeStamp(
            directory = targetDir,
            stamp = InstalledModelStamp(
                modelId = modelId,
                versionHash = declaredVersionHash,
                files = fileHashes,
            ),
        )
        return targetDir
    }

    private fun copyAssetAtomically(assetPath: String, targetFile: File): String {
        targetFile.parentFile?.mkdirs()
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        appContext.assets.open(assetPath).use { rawIn ->
            BufferedInputStream(rawIn, IO_BUFFER_BYTES).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(IO_BUFFER_BYTES)
                    var read = input.read(buffer)
                    while (read >= 0) {
                        if (read > 0) {
                            digest.update(buffer, 0, read)
                            output.write(buffer, 0, read)
                        }
                        read = input.read(buffer)
                    }
                    output.fd.sync()
                }
            }
        }
        if (targetFile.exists()) {
            targetFile.delete()
        }
        check(tempFile.renameTo(targetFile)) {
            "Failed to atomically move ${tempFile.absolutePath} -> ${targetFile.absolutePath}"
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun computeAssetSha256(assetPath: String): String {
        return appContext.assets.open(assetPath).use { stream ->
            sha256Stream(stream)
        }
    }

    private fun writeStamp(directory: File, stamp: InstalledModelStamp) {
        val stampFile = File(directory, STAMP_FILENAME)
        val tmp = File(directory, "$STAMP_FILENAME.tmp")
        tmp.writeText(json.encodeToString(InstalledModelStamp.serializer(), stamp))
        if (stampFile.exists()) stampFile.delete()
        tmp.renameTo(stampFile)
    }

    private fun readStampOrNull(stampFile: File): InstalledModelStamp? {
        if (!stampFile.isFile) return null
        return runCatching {
            json.decodeFromString(InstalledModelStamp.serializer(), stampFile.readText())
        }.getOrNull()
    }

    private fun extractTarBz2(archive: File, destDir: File) {
        val process = ProcessBuilder(
            "tar",
            "-xjf",
            archive.absolutePath,
            "-C",
            destDir.absolutePath,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val exitCode = process.waitFor()
        check(exitCode == 0) {
            "tar extraction failed with code $exitCode: $output"
        }
    }

    private fun computeDirectoryBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown()
            .filter { it.isFile && it.name != STAMP_FILENAME }
            .sumOf { it.length() }
    }

    data class ExtractedCoreModels(
        val sileroVadFile: File,
        val moonshineTinyDir: File,
    )

    companion object {
        const val MODELS_DIR_NAME = "models"
        const val ASSETS_MODELS_PREFIX = "models"
        const val BUNDLE_MANIFEST_FILENAME = "bundle_manifest.json"
        const val SILERO_VAD_FILENAME = "silero_vad.onnx"
        const val CALIBRATION_SAMPLE_ASSET_PATH = "samples/calibration_speech_5s.wav"
        const val CALIBRATION_SAMPLE_CACHE_FILENAME = "calibration_speech_5s.wav"
        private const val STAMP_FILENAME = ".model_stamp.json"

        const val MODEL_MOONSHINE_TINY_EN = "sherpa-onnx-moonshine-tiny-en-int8"
        const val MODEL_MOONSHINE_BASE_EN = "sherpa-onnx-moonshine-base-en-int8"
        const val MODEL_PARAKEET_TDT_0_6B_INT8 = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8"

        const val EXPECTED_SILERO_VAD_SHA256 =
            "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"
        const val EXPECTED_MOONSHINE_TINY_ARCHIVE_SHA256 =
            "d5fe6ec4334fef36255b2a4010412cad4c007e33103fec62fb5d17cad88086f2"
        const val EXPECTED_MOONSHINE_BASE_ARCHIVE_SHA256 =
            "21870cecaa2e44e4e2bf63e02d1072bed183ccd10284871353bd9d24dad14e5e"
        const val EXPECTED_PARAKEET_TDT_ARCHIVE_SHA256 =
            "6fc4426b54aa549a0019b8a75b8dea59164e71790a37ac56a045ad57f915f714"

        const val SAMPLE_RATE_HZ = 16_000
        const val DEFAULT_ASR_THREADS = 2
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val BYTES_PER_MB = 1024.0f * 1024.0f

        val MOONSHINE_V1_REQUIRED_FILES = listOf(
            "preprocess.onnx",
            "encode.int8.onnx",
            "uncached_decode.int8.onnx",
            "cached_decode.int8.onnx",
            "tokens.txt",
        )

        val PARAKEET_TDT_REQUIRED_FILES = listOf(
            "encoder.int8.onnx",
            "decoder.int8.onnx",
            "joiner.int8.onnx",
            "tokens.txt",
        )

        val CATALOG: List<AsrModelDescriptor> = listOf(
            AsrModelDescriptor(
                id = MODEL_MOONSHINE_TINY_EN,
                displayName = "Moonshine Tiny EN (int8)",
                architecture = AsrModelArchitecture.MOONSHINE,
                bundledInAssets = true,
                approximateSizeMb = 118,
                requiredFiles = MOONSHINE_V1_REQUIRED_FILES,
            ),
            AsrModelDescriptor(
                id = MODEL_MOONSHINE_BASE_EN,
                displayName = "Moonshine Base EN (int8)",
                architecture = AsrModelArchitecture.MOONSHINE,
                bundledInAssets = false,
                approximateSizeMb = 250,
                downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-base-en-int8.tar.bz2",
                expectedArchiveSha256 = EXPECTED_MOONSHINE_BASE_ARCHIVE_SHA256,
                requiredFiles = MOONSHINE_V1_REQUIRED_FILES,
            ),
            AsrModelDescriptor(
                id = MODEL_PARAKEET_TDT_0_6B_INT8,
                displayName = "NeMo Parakeet TDT 0.6B v2 (int8)",
                architecture = AsrModelArchitecture.NEMO_TRANSDUCER,
                bundledInAssets = false,
                approximateSizeMb = 482,
                downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8.tar.bz2",
                expectedArchiveSha256 = EXPECTED_PARAKEET_TDT_ARCHIVE_SHA256,
                requiredFiles = PARAKEET_TDT_REQUIRED_FILES,
            ),
        )

        val CATALOG_BY_ID: Map<String, AsrModelDescriptor> = CATALOG.associateBy { it.id }

        fun sha256File(file: File): String {
            FileInputStream(file).buffered(IO_BUFFER_BYTES).use { stream ->
                return sha256Stream(stream)
            }
        }

        private fun sha256Stream(input: InputStream): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(IO_BUFFER_BYTES)
            var read = input.read(buffer)
            while (read >= 0) {
                if (read > 0) digest.update(buffer, 0, read)
                read = input.read(buffer)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
