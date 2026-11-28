package org.localmic.app.asr

/**
 * Offline local ASR transcriber backed by `sherpa-onnx` (`Moonshine Tiny`, `Moonshine Base`,
 * or `NeMo Parakeet TDT 0.6B int8`), strictly serialized through [AsrEngineActor].
 */
class SherpaOfflineTranscriber(
    private val engineActor: AsrEngineActor,
    private val modelManager: ModelManager,
    override val modelId: String = ModelManager.MODEL_MOONSHINE_TINY_EN,
    private val numThreads: Int = ModelManager.DEFAULT_ASR_THREADS,
) : Transcriber {

    override suspend fun transcribe(pcm16k: FloatArray): TranscriptResult {
        return transcribeInternal(pcm16k = pcm16k, usedFallback = false)
    }

    suspend fun transcribeAsFallback(pcm16k: FloatArray): TranscriptResult {
        return transcribeInternal(pcm16k = pcm16k, usedFallback = true)
    }

    private suspend fun transcribeInternal(
        pcm16k: FloatArray,
        usedFallback: Boolean,
    ): TranscriptResult {
        if (modelId == ModelManager.MODEL_MOONSHINE_TINY_EN && !modelManager.isModelInstalled(modelId)) {
            modelManager.ensureMoonshineTinyExtracted()
        }
        val spec = modelManager.buildRecognizerModelSpec(
            modelId = modelId,
            numThreads = numThreads,
        )
        return engineActor.transcribeWithModel(
            spec = spec,
            pcm16k = pcm16k,
            usedFallback = usedFallback,
        )
    }
}
