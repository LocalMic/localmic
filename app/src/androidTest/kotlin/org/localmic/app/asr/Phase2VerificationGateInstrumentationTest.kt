package org.localmic.app.asr

import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localmic.app.audio.AudioChunkDecoder
import org.localmic.app.audio.OpusChunkEncoder
import org.localmic.app.audio.SileroVadProcessor

/**
 * Verification Gate 2 (Real Android Silicon / MediaCodec / MediaMuxer / sherpa-onnx JNI):
 * 1. Extracts bundled `silero_vad.onnx` and `sherpa-onnx-moonshine-tiny-en-int8` via [ModelManager].
 * 2. Loads 5.0s `16kHz` PCM English speech clip -> encodes to `.ogg` (24 kbps OGG/Opus) via [OpusChunkEncoder].
 * 3. Decodes `.ogg` back to normalized `16kHz` mono `FloatArray` via [AudioChunkDecoder].
 * 4. Runs real native Silero VAD + [SherpaOfflineTranscriber] inside [AsrEngineActor] across multiple
 *    model load/release cycles to verify intelligible transcription and zero unbounded JNI heap leaks.
 */
@RunWith(AndroidJUnit4::class)
class Phase2VerificationGateInstrumentationTest {

    @Test
    fun gate2_encode5sPcmToOgg_decodeTo16kFloat_transcribeWithMoonshineAndVerifyNoJniLeaks(): Unit = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val testContext = InstrumentationRegistry.getInstrumentation().context

        val workDir = File(targetContext.cacheDir, "gate2_${System.currentTimeMillis()}").apply {
            mkdirs()
        }
        val wav5sFile = File(workDir, "input_5s.wav")
        testContext.assets.open("gate2_speech_5s.wav").use { input ->
            wav5sFile.outputStream().use { output -> input.copyTo(output) }
        }

        val decoder = AudioChunkDecoder()
        val encoder = OpusChunkEncoder()
        val modelManager = ModelManager(targetContext)
        val engineActor = AsrEngineActor()

        try {
            // 1. Decode 5.0s 16kHz PCM reference WAV
            val sourcePcm5s = decoder.decodeFile(wav5sFile)
            assertTrue(
                "Expected ~80,000 samples for 5s @ 16kHz, got ${sourcePcm5s.size}",
                sourcePcm5s.size in 79_000..81_000,
            )

            // 2. Encode 5s PCM -> 24kbps OGG/Opus via MediaCodec + MediaMuxer
            val oggFile = File(workDir, "encoded_5s.ogg")
            val encodedChunk = encoder.encodePcmFloatToOgg(sourcePcm5s, oggFile)
            assertTrue("OGG file must exist and be non-empty", oggFile.isFile && encodedChunk.sizeBytes > 1_000L)
            assertTrue(
                "24kbps OGG for 5s should be compact (< 40 KB), got ${encodedChunk.sizeBytes}",
                encodedChunk.sizeBytes < 40_000L,
            )

            // 3. Decode .ogg back to 16kHz mono FloatArray [-1.0f, 1.0f] via MediaExtractor + MediaCodec
            val decodedOggPcm = decoder.decodeFile(oggFile)
            assertTrue(
                "Decoded 16kHz PCM from OGG should span ~5.0s (got ${decodedOggPcm.size} samples)",
                decodedOggPcm.size in 76_000..84_000,
            )
            assertTrue(
                "Decoded samples must stay normalized within [-1.0f, 1.0f]",
                decodedOggPcm.all { it.isFinite() && it in -1.0f..1.0f },
            )

            // 4. Extract bundled Silero VAD + Moonshine Tiny EN int8
            val extracted = modelManager.ensureBundledModelsExtracted()
            assertTrue(extracted.sileroVadFile.isFile)
            assertTrue(modelManager.isModelInstalled(ModelManager.MODEL_MOONSHINE_TINY_EN))

            // 5. Verify native Silero VAD scores real speech above 0.50
            engineActor.initializeVad(extracted.sileroVadFile.absolutePath)
            val vadProcessor = SileroVadProcessor(engineActor = engineActor)
            var maxVadProb = 0.0f
            var offset = 0
            while (offset + SileroVadProcessor.WINDOW_SAMPLES <= decodedOggPcm.size) {
                val win = decodedOggPcm.copyOfRange(offset, offset + SileroVadProcessor.WINDOW_SAMPLES)
                val p = engineActor.computeVadProbability(win)
                if (p > maxVadProb) maxVadProb = p
                vadProcessor.processWindow(win)
                offset += SileroVadProcessor.WINDOW_SAMPLES
            }
            assertTrue("Real Silero VAD must detect speech > 0.50 (got $maxVadProb)", maxVadProb > 0.50f)

            // 6. Transcribe decoded OGG PCM via SherpaOfflineTranscriber (Moonshine Tiny EN int8)
            val transcriber = SherpaOfflineTranscriber(
                engineActor = engineActor,
                modelManager = modelManager,
            )
            val result = transcriber.transcribe(decodedOggPcm)
            val normalizedTranscript = result.text.lowercase()
            assertFalse("Transcript from decoded OGG must not be blank", normalizedTranscript.isBlank())
            assertTrue(
                "Expected Moonshine transcript to match LibriSpeech utterance ('after early nightfall...'), got: '${result.text}'",
                normalizedTranscript.contains("nightfall") ||
                    normalizedTranscript.contains("yellow") ||
                    normalizedTranscript.contains("lamps"),
            )
            assertTrue("Expected sub-realtime RTF (< 1.5) on device, got ${result.rtf}", result.rtf < 1.5f)

            // 7. JNI Native Heap Leak Check across repeated load -> decode -> release cycles
            engineActor.releaseRecognizer()
            System.gc()
            val baselineNativeHeapBytes = Debug.getNativeHeapAllocatedSize()

            val spec = modelManager.buildRecognizerModelSpec(ModelManager.MODEL_MOONSHINE_TINY_EN)
            repeat(3) {
                engineActor.loadModel(spec)
                val iterResult = engineActor.transcribeLoaded(decodedOggPcm)
                assertTrue(iterResult.text.isNotBlank())
                engineActor.releaseRecognizer()
            }
            engineActor.releaseAll()
            System.gc()

            val afterNativeHeapBytes = Debug.getNativeHeapAllocatedSize()
            val retainedDeltaMb = (afterNativeHeapBytes - baselineNativeHeapBytes).toDouble() / (1024.0 * 1024.0)
            // Moonshine Tiny weights are ~118 MB; if .release() leaked native pointers, 3 cycles would retain >300 MB.
            assertTrue(
                "Native heap grew excessively after releaseAll() (+%.2f MB), indicating a JNI leak".format(retainedDeltaMb),
                retainedDeltaMb < 25.0,
            )
        } finally {
            engineActor.shutdown()
            workDir.deleteRecursively()
        }
    }
}
