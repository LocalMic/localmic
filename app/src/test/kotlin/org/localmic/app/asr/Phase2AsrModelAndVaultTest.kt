package org.localmic.app.asr

import android.content.Context
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.SpeechRecognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.audio.AudioChunkDecoder
import org.localmic.app.audio.AudioVaultManager
import org.localmic.app.audio.CommittedUtteranceAudio
import org.localmic.app.audio.VaultAudioFormat
import org.localmic.app.audio.VaultRetentionPolicy
import org.localmic.app.audio.VaultRetentionTtl
import org.localmic.app.billing.EntitlementRepository
import org.localmic.app.billing.EntitlementState
import org.localmic.app.billing.ProFeature
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Phase2AsrModelAndVaultTest {

    private class FakeEntitlementRepository(var proUnlocked: Boolean) : EntitlementRepository {
        private val state = MutableStateFlow(EntitlementState(proUnlocked, "TEST"))
        override val entitlementState: StateFlow<EntitlementState> = state
        override fun hasFeature(feature: ProFeature): Boolean = proUnlocked
        override suspend fun refreshEntitlements() {}
    }

    private class FakeTrackingBackend(
        private val decodeGate: CompletableDeferred<Unit>? = null,
    ) : SherpaNativeBackend {
        val inFlightDecode = AtomicBoolean(false)
        val releasedWhileInFlight = AtomicBoolean(false)
        val recognizerCreateCount = AtomicInteger(0)
        val recognizerReleaseCount = AtomicInteger(0)
        val vadReleaseCount = AtomicInteger(0)

        override fun createVad(
            modelPath: String,
            threshold: Float,
            windowSize: Int,
            sampleRateHz: Int,
        ): NativeVadSession {
            return object : NativeVadSession {
                override fun computeProbability(window512: FloatArray): Float = 0.75f
                override fun reset() {}
                override fun close() {
                    vadReleaseCount.incrementAndGet()
                }
            }
        }

        override fun createRecognizer(spec: SherpaModelSpec): NativeOfflineRecognizerSession {
            recognizerCreateCount.incrementAndGet()
            return object : NativeOfflineRecognizerSession {
                override val modelSpec: SherpaModelSpec = spec

                override fun decodeWaveform(pcm16k: FloatArray, sampleRateHz: Int): String {
                    inFlightDecode.set(true)
                    try {
                        decodeGate?.let { gate -> runBlocking { gate.await() } }
                        return "decoded:${spec.modelId}:${pcm16k.size}"
                    } finally {
                        inFlightDecode.set(false)
                    }
                }

                override fun close() {
                    if (inFlightDecode.get()) {
                        releasedWhileInFlight.set(true)
                    }
                    recognizerReleaseCount.incrementAndGet()
                }
            }
        }
    }

    @Test
    fun asrEngineActor_serializesConcurrentModelSwapAndWaitsForInFlightDecodeBeforeRelease(): Unit = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val backend = FakeTrackingBackend(decodeGate = gate)
        val actor = AsrEngineActor(backend = backend)

        val specA = SherpaModelSpec.Moonshine(
            modelId = "model-a",
            preprocessorPath = "/tmp/a/p.onnx",
            encoderPath = "/tmp/a/e.onnx",
            uncachedDecoderPath = "/tmp/a/u.onnx",
            cachedDecoderPath = "/tmp/a/c.onnx",
            tokensPath = "/tmp/a/t.txt",
        )
        val specB = specA.copy(modelId = "model-b")

        val firstDecode = async {
            actor.transcribeWithModel(specA, FloatArray(16_000) { 0.1f })
        }
        // Let firstDecode enter decodeWaveform
        delay(50)

        val swapAndDecodeSecond = async {
            actor.transcribeWithModel(specB, FloatArray(8_000) { 0.2f })
        }

        delay(50)
        // While first decode is still gated, old model MUST NOT have been released!
        assertEquals(0, backend.recognizerReleaseCount.get())
        assertFalse(backend.releasedWhileInFlight.get())

        gate.complete(Unit)

        val res1 = firstDecode.await()
        val res2 = swapAndDecodeSecond.await()

        assertEquals("decoded:model-a:16000", res1.text)
        assertEquals("decoded:model-b:8000", res2.text)
        assertFalse(backend.releasedWhileInFlight.get())
        assertEquals(1, backend.recognizerReleaseCount.get())

        actor.shutdown()
        assertEquals(2, backend.recognizerReleaseCount.get())
    }

    @Test
    fun androidNativeTranscriber_runsOnMainThreadStreamsPcmPipeAndFallsBackToMoonshineOnBusy(): Unit = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val backend = FakeTrackingBackend()
        val actor = AsrEngineActor(backend = backend)
        val tempModelsDir = File(context.cacheDir, "fake_models_${System.nanoTime()}").apply { mkdirs() }
        val moonshineDir = File(tempModelsDir, ModelManager.MODEL_MOONSHINE_TINY_EN).apply { mkdirs() }
        ModelManager.MOONSHINE_V1_REQUIRED_FILES.forEach { name ->
            File(moonshineDir, name).writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val modelManager = ModelManager(context = context, rootModelsDir = tempModelsDir)
        val fallback = SherpaOfflineTranscriber(engineActor = actor, modelManager = modelManager)

        val testMainDispatcher = kotlinx.coroutines.newSingleThreadContext("FakeMainThread")
        try {
            var invokedOnConfiguredMainDispatcher = false
            var bytesReadFromPipe = 0

            val succeedingDriver = object : OnDeviceSpeechSessionDriver {
                override fun isOnDeviceRecognitionAvailable(context: Context): Boolean = true

                override suspend fun recognizeFromPipeOnMain(
                    context: Context,
                    readPipeFd: ParcelFileDescriptor,
                    languageTag: String,
                ): NativeSpeechAttemptOutcome {
                    invokedOnConfiguredMainDispatcher = Thread.currentThread().name.contains("FakeMainThread")
                    val bytes = withContextIo {
                        ParcelFileDescriptor.AutoCloseInputStream(readPipeFd).use { it.readBytes() }
                    }
                    bytesReadFromPipe = bytes.size
                    return NativeSpeechAttemptOutcome.Success("live pipe transcript")
                }
            }

            val nativeSuccess = AndroidNativeTranscriber(
                context = context,
                fallbackTranscriber = fallback,
                driver = succeedingDriver,
                mainDispatcher = testMainDispatcher,
            )

            val pcm1s = FloatArray(16_000) { 0.25f }
            val okResult = nativeSuccess.transcribe(pcm1s)
            assertTrue(invokedOnConfiguredMainDispatcher)
            assertEquals(32_000, bytesReadFromPipe)
            assertEquals("live pipe transcript", okResult.text)
            assertFalse(okResult.usedFallback)

            // Verify fallback to Moonshine Tiny when recognizer emits ERROR_RECOGNIZER_BUSY
            val busyDriver = object : OnDeviceSpeechSessionDriver {
                override fun isOnDeviceRecognitionAvailable(context: Context): Boolean = true
                override suspend fun recognizeFromPipeOnMain(
                    context: Context,
                    readPipeFd: ParcelFileDescriptor,
                    languageTag: String,
                ): NativeSpeechAttemptOutcome {
                    return NativeSpeechAttemptOutcome.RecoverableFailure(
                        errorCode = SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                        reason = "busy",
                    )
                }
            }
            val nativeFallback = AndroidNativeTranscriber(
                context = context,
                fallbackTranscriber = fallback,
                driver = busyDriver,
                mainDispatcher = testMainDispatcher,
            )
            val fallbackResult = nativeFallback.transcribe(pcm1s)
            assertTrue(fallbackResult.usedFallback)
            assertEquals(ModelManager.MODEL_MOONSHINE_TINY_EN, fallbackResult.modelId)
            assertTrue(fallbackResult.text.startsWith("decoded:${ModelManager.MODEL_MOONSHINE_TINY_EN}"))
        } finally {
            testMainDispatcher.close()
        }

        actor.shutdown()
        tempModelsDir.deleteRecursively()
    }

    @Test
    fun modelManager_extractsBundledAssetsIdempotently_andReExtractsWhenStampChanges() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val targetDir = File(context.filesDir, "models_test_${System.nanoTime()}")
        val manager = ModelManager(context = context, rootModelsDir = targetDir)

        val extracted = manager.ensureBundledModelsExtracted()
        assertTrue(extracted.sileroVadFile.isFile && extracted.sileroVadFile.length() > 100_000L)
        assertTrue(manager.isModelInstalled(ModelManager.MODEL_MOONSHINE_TINY_EN))

        val tokensFile = File(extracted.moonshineTinyDir, "tokens.txt")
        val initialSha = ModelManager.sha256File(tokensFile)
        assertEquals(
            "1165c2aeb9f72f457a83be2d459a09054f27490acd9b41bd43794dfd25e296ea",
            initialSha,
        )

        // Corrupt stamp versionHash -> ensureBundledModelsExtracted must re-extract cleanly
        File(extracted.moonshineTinyDir, ".model_stamp.json")
            .writeText("""{"modelId":"sherpa-onnx-moonshine-tiny-en-int8","versionHash":"stale","files":{}}""")
        tokensFile.writeText("corrupted")

        manager.ensureBundledModelsExtracted()
        assertEquals(initialSha, ModelManager.sha256File(tokensFile))

        targetDir.deleteRecursively()
    }

    @Test
    fun audioVaultManager_deletesEphemeralForFree_andEnforcesTtlAndQuotaForPro() = runTest {
        val context: Context = RuntimeEnvironment.getApplication()
        val baseDir = File(context.cacheDir, "vault_test_${System.nanoTime()}").apply { mkdirs() }
        val cacheRoot = File(baseDir, "cache").apply { mkdirs() }
        val filesRoot = File(baseDir, "files").apply { mkdirs() }
        var fakeClockMs = 1_700_000_000_000L
        val entitlements = FakeEntitlementRepository(proUnlocked = false)

        val vault = AudioVaultManager(
            cacheRootDir = cacheRoot,
            filesRootDir = filesRoot,
            entitlementRepository = entitlements,
            clockEpochMs = { fakeClockMs },
        )

        val samplePcm = FloatArray(8_000) { 0.2f }
        val stagedFree = vault.stageEphemeralUtterance("u_free_1", samplePcm, VaultAudioFormat.WAV_PCM16)
        assertTrue(stagedFree.exists())

        val freeOutcome = vault.finalizeUtteranceAudio(
            utteranceId = "u_free_1",
            pcm16k = samplePcm,
            stagedCacheFile = stagedFree,
        )
        assertEquals(CommittedUtteranceAudio.DeletedEphemeral, freeOutcome)
        assertFalse(stagedFree.exists())
        assertEquals(0L, vault.computeVaultUsageBytesBlocking())

        // Unlock Pro and test WAV persistence + 7-day TTL + strict byte quota
        entitlements.proUnlocked = true
        val policy = VaultRetentionPolicy(
            ttl = VaultRetentionTtl.DAYS_7,
            maxStorageBytes = 40_000L, // Fits at most two ~16KB 0.5s WAV files
            preferredFormat = VaultAudioFormat.WAV_PCM16,
        )

        val r1 = vault.finalizeUtteranceAudio(
            utteranceId = "u_pro_1",
            pcm16k = samplePcm,
            policy = policy,
            capturedAtEpochMs = fakeClockMs,
        ) as CommittedUtteranceAudio.PersistedInVault
        assertTrue(r1.file.exists())

        // Decode WAV via AudioChunkDecoder to verify lossless roundtrip
        val decodedWav = AudioChunkDecoder().decodeFile(r1.file)
        assertEquals(samplePcm.size, decodedWav.size)
        assertEquals(0.2f, decodedWav[100], 0.01f)

        // Advance 2 days and add 2 more files -> quota (40KB) must evict oldest (u_pro_1)
        fakeClockMs += 2 * AudioVaultManager.MILLIS_PER_DAY
        val r2 = vault.finalizeUtteranceAudio(
            utteranceId = "u_pro_2",
            pcm16k = samplePcm,
            policy = policy,
            capturedAtEpochMs = fakeClockMs,
        ) as CommittedUtteranceAudio.PersistedInVault

        fakeClockMs += 1_000L
        val r3 = vault.finalizeUtteranceAudio(
            utteranceId = "u_pro_3",
            pcm16k = samplePcm,
            policy = policy,
            capturedAtEpochMs = fakeClockMs,
        ) as CommittedUtteranceAudio.PersistedInVault

        assertFalse("Oldest file should be pruned by quota", r1.file.exists())
        assertTrue(r2.file.exists())
        assertTrue(r3.file.exists())
        assertTrue(vault.computeVaultUsageBytesBlocking() <= policy.maxStorageBytes)

        // Advance 8 days -> 7d TTL must expire r2 and r3
        fakeClockMs += 8 * AudioVaultManager.MILLIS_PER_DAY
        val pruneReport = vault.pruneVault(policy = policy)
        assertEquals(2, pruneReport.deletedExpiredCount)
        assertEquals(0L, pruneReport.remainingVaultBytes)

        baseDir.deleteRecursively()
    }

    private suspend fun <T> withContextIo(block: () -> T): T {
        return kotlinx.coroutines.withContext(Dispatchers.IO) { block() }
    }
}
