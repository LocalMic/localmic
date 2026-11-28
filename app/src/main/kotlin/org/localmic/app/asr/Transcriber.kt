package org.localmic.app.asr

enum class CaptureMode {
    ECO,
    BALANCED,
    PERFORMANCE,
}

enum class AsrModelArchitecture {
    MOONSHINE,
    NEMO_TRANSDUCER,
}

data class TranscriptResult(
    val text: String,
    val modelId: String,
    val audioDurationMs: Long,
    val inferenceMs: Long,
    val rtf: Float,
    val usedFallback: Boolean = false,
)

interface Transcriber {
    val modelId: String

    suspend fun transcribe(pcm16k: FloatArray): TranscriptResult
}
