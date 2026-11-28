package org.localmic.app.audio

import kotlin.math.sqrt
import org.localmic.app.asr.AsrEngineActor

fun interface VadProbabilityScorer {
    suspend fun scoreWindow(window512: FloatArray): Float
}

enum class UtteranceCutReason {
    TRAILING_SILENCE,
    SOFT_VALLEY_SPLIT,
    HARD_MAX_SPLIT,
    MANUAL_FLUSH,
}

data class VadUtteranceSegment(
    val samples: FloatArray,
    val durationMs: Long,
    val cutReason: UtteranceCutReason,
    val peakProbability: Float,
)

data class VadFrameTelemetry(
    val probability: Float,
    val isInSpeech: Boolean,
    val accumulatedSpeechMs: Long,
)

/**
 * Silero VAD 32ms (`512`-sample @ `16kHz`) framing, `400ms` pre-roll circular buffer,
 * `300ms` transient noise spike filter, `1200ms` trailing silence cutoff (+ `200ms` post-roll),
 * and `25.0s–30.0s` `160ms` lowest-RMS valley soft-split (with `30.0s` hard split + `300ms` overlap).
 */
class SileroVadProcessor(
    private val probabilityScorer: VadProbabilityScorer,
    private val speechThreshold: Float = DEFAULT_SPEECH_THRESHOLD,
    private val preRollFramesCount: Int = DEFAULT_PRE_ROLL_FRAMES, // 13 frames = 416ms (~400ms)
    private val minSpeechMs: Long = DEFAULT_MIN_SPEECH_MS, // 300ms
    private val trailingSilenceCutoffMs: Long = DEFAULT_TRAILING_SILENCE_MS, // 1200ms
    private val postRollPaddingMs: Long = DEFAULT_POST_ROLL_PADDING_MS, // 200ms
    private val softSplitStartMs: Long = DEFAULT_SOFT_SPLIT_START_MS, // 25_000ms
    private val hardSplitMaxMs: Long = DEFAULT_HARD_SPLIT_MAX_MS, // 30_000ms
    private val hardSplitOverlapMs: Long = DEFAULT_HARD_SPLIT_OVERLAP_MS, // 300ms
    private val onSpeechTriggered: () -> Unit = {},
    private val onSpeechResetToListening: () -> Unit = {},
    private val onFrameTelemetry: (VadFrameTelemetry) -> Unit = {},
) {
    constructor(
        engineActor: AsrEngineActor,
        speechThreshold: Float = DEFAULT_SPEECH_THRESHOLD,
        onSpeechTriggered: () -> Unit = {},
        onSpeechResetToListening: () -> Unit = {},
        onFrameTelemetry: (VadFrameTelemetry) -> Unit = {},
    ) : this(
        probabilityScorer = VadProbabilityScorer { window -> engineActor.computeVadProbability(window) },
        speechThreshold = speechThreshold,
        onSpeechTriggered = onSpeechTriggered,
        onSpeechResetToListening = onSpeechResetToListening,
        onFrameTelemetry = onFrameTelemetry,
    )

    // Circular buffer of 512-sample windows for 400ms pre-roll while LISTENING
    private val preRollRing: Array<FloatArray> = Array(preRollFramesCount) { FloatArray(WINDOW_SAMPLES) }
    private var preRollWriteIndex: Int = 0
    private var preRollFilledCount: Int = 0

    // Growable utterance buffer while candidate/confirmed speech is active
    private var utteranceFrames = ArrayList<FloatArray>(INITIAL_UTTERANCE_FRAMES_CAPACITY)
    private var preRollInjectedFrames: Int = 0
    private var isTrackingUtterance: Boolean = false
    private var speechFramesCount: Int = 0
    private var consecutiveSilenceFramesCount: Int = 0
    private var peakSpeechProbability: Float = 0.0f
    private var hasNotifiedSpeechStart: Boolean = false

    val isInSpeech: Boolean
        get() = isTrackingUtterance

    /**
     * Processes an arbitrary chunk of normalized `16kHz` mono PCM (`[-1.0f, 1.0f]`),
     * slicing into exact `512`-sample (`32ms`) windows and returning any completed utterances.
     */
    suspend fun processSamples(samples: FloatArray): List<VadUtteranceSegment> {
        if (samples.isEmpty()) return emptyList()
        val emitted = ArrayList<VadUtteranceSegment>(1)
        var offset = 0
        while (offset + WINDOW_SAMPLES <= samples.size) {
            val window = samples.copyOfRange(offset, offset + WINDOW_SAMPLES)
            processWindowInternal(window)?.let { emitted += it }
            offset += WINDOW_SAMPLES
        }
        return emitted
    }

    /**
     * Processes a single `512`-sample (`32ms` @ `16kHz`) PCM window.
     */
    suspend fun processWindow(window512: FloatArray): VadUtteranceSegment? {
        require(window512.size == WINDOW_SAMPLES) {
            "Expected $WINDOW_SAMPLES samples (32ms @ 16kHz), got ${window512.size}"
        }
        return processWindowInternal(window512.copyOf())
    }

    /**
     * Flushes any active speech segment on pause/stop if it meets [minSpeechMs] (or [minFlushDurationMs]).
     */
    fun flushActiveUtterance(minFlushDurationMs: Long = minSpeechMs): VadUtteranceSegment? {
        if (!isTrackingUtterance) return null
        val activeDurationMs = activeNonPreRollDurationMs()
        val speechDurationMs = speechFramesCount * FRAME_DURATION_MS
        if (speechDurationMs < minSpeechMs || activeDurationMs < minFlushDurationMs) {
            resetTrackingState(notifyListening = hasNotifiedSpeechStart)
            return null
        }
        val merged = flattenFrames(utteranceFrames, utteranceFrames.size)
        val peak = peakSpeechProbability
        resetTrackingState(notifyListening = hasNotifiedSpeechStart)
        return VadUtteranceSegment(
            samples = merged,
            durationMs = (merged.size * 1000L) / SAMPLE_RATE_HZ,
            cutReason = UtteranceCutReason.MANUAL_FLUSH,
            peakProbability = peak,
        )
    }

    fun reset() {
        preRollWriteIndex = 0
        preRollFilledCount = 0
        resetTrackingState(notifyListening = hasNotifiedSpeechStart)
    }

    private suspend fun processWindowInternal(windowCopy: FloatArray): VadUtteranceSegment? {
        val prob = probabilityScorer.scoreWindow(windowCopy).coerceIn(0.0f, 1.0f)
        val isSpeechFrame = prob >= speechThreshold

        if (!isTrackingUtterance) {
            if (!isSpeechFrame) {
                pushPreRollWindow(windowCopy)
                onFrameTelemetry(
                    VadFrameTelemetry(
                        probability = prob,
                        isInSpeech = false,
                        accumulatedSpeechMs = 0L,
                    ),
                )
                return null
            }

            // Triggered: prepend retained 400ms pre-roll circular buffer so leading consonants survive
            isTrackingUtterance = true
            utteranceFrames.clear()
            preRollInjectedFrames = drainPreRollInto(utteranceFrames)
            utteranceFrames.add(windowCopy)
            speechFramesCount = 1
            consecutiveSilenceFramesCount = 0
            peakSpeechProbability = prob
            hasNotifiedSpeechStart = true
            onSpeechTriggered()

            onFrameTelemetry(
                VadFrameTelemetry(
                    probability = prob,
                    isInSpeech = true,
                    accumulatedSpeechMs = activeNonPreRollDurationMs(),
                ),
            )
            return null
        }

        // Currently tracking an utterance
        utteranceFrames.add(windowCopy)
        if (prob > peakSpeechProbability) {
            peakSpeechProbability = prob
        }

        if (isSpeechFrame) {
            speechFramesCount++
            consecutiveSilenceFramesCount = 0
        } else {
            consecutiveSilenceFramesCount++
        }

        val silenceMs = consecutiveSilenceFramesCount * FRAME_DURATION_MS
        val speechMs = speechFramesCount * FRAME_DURATION_MS
        val activeSpeechSpanMs = activeNonPreRollDurationMs()

        onFrameTelemetry(
            VadFrameTelemetry(
                probability = prob,
                isInSpeech = true,
                accumulatedSpeechMs = activeSpeechSpanMs,
            ),
        )

        // 1. Check normal trailing silence cutoff (1200ms)
        if (silenceMs >= trailingSilenceCutoffMs) {
            // Minimum speech filter (300ms): discard transient clicks/coughs without waking ASR
            if (speechMs < minSpeechMs) {
                seedPreRollFromTail(utteranceFrames)
                resetTrackingState(notifyListening = hasNotifiedSpeechStart)
                return null
            }

            // Retain 200ms post-roll padding while trimming the remaining ~1000ms of dead silence
            val silenceFramesToTrim = ((trailingSilenceCutoffMs - postRollPaddingMs).coerceAtLeast(0L) / FRAME_DURATION_MS)
                .toInt()
                .coerceAtMost(consecutiveSilenceFramesCount)
            val emitFrameCount = (utteranceFrames.size - silenceFramesToTrim).coerceAtLeast(1)
            val samples = flattenFrames(utteranceFrames, emitFrameCount)
            val peak = peakSpeechProbability

            // Keep trailing silence frames in pre-roll ring in case immediate speech follows
            seedPreRollFromTail(utteranceFrames)
            resetTrackingState(notifyListening = hasNotifiedSpeechStart)

            return VadUtteranceSegment(
                samples = samples,
                durationMs = (samples.size * 1000L) / SAMPLE_RATE_HZ,
                cutReason = UtteranceCutReason.TRAILING_SILENCE,
                peakProbability = peak,
            )
        }

        // 2. Long continuous speech soft-split (25.0s .. 30.0s) & hard-split (30.0s)
        if (activeSpeechSpanMs >= hardSplitMaxMs) {
            return splitLongUtteranceAt30s()
        }

        if (activeSpeechSpanMs >= softSplitStartMs) {
            val valleySegment = trySoftSplitAtDeepValley()
            if (valleySegment != null) {
                return valleySegment
            }
        }

        return null
    }

    /**
     * Between 25.0s and 30.0s, split cleanly if the most recent 160ms (5 frames) forms a clear low-RMS
     * energy dip (natural breath/syllable pause). Otherwise wait until a deeper valley or 30.0s,
     * where we split at the absolute lowest 160ms RMS valley across the entire 25s–30s window.
     */
    private fun trySoftSplitAtDeepValley(): VadUtteranceSegment? {
        val totalFrames = utteranceFrames.size
        if (totalFrames < VALLEY_WINDOW_FRAMES) return null
        val tailRms = computeWindowRms(utteranceFrames, totalFrames - VALLEY_WINDOW_FRAMES, VALLEY_WINDOW_FRAMES)
        if (tailRms > IMMEDIATE_VALLEY_RMS_THRESHOLD) {
            return null
        }
        return emitSplitAtFrameIndex(
            splitFrameExclusive = totalFrames,
            overlapFrames = 0,
            reason = UtteranceCutReason.SOFT_VALLEY_SPLIT,
        )
    }

    private fun splitLongUtteranceAt30s(): VadUtteranceSegment {
        val softStartFrameIndex = (preRollInjectedFrames + (softSplitStartMs / FRAME_DURATION_MS).toInt())
            .coerceIn(0, (utteranceFrames.size - VALLEY_WINDOW_FRAMES).coerceAtLeast(0))
        val lastCandidateStart = (utteranceFrames.size - VALLEY_WINDOW_FRAMES).coerceAtLeast(softStartFrameIndex)

        var bestStartFrame = -1
        var lowestRms = Float.MAX_VALUE
        var overallMaxRms = 0.0f

        for (start in softStartFrameIndex..lastCandidateStart) {
            val rms = computeWindowRms(utteranceFrames, start, VALLEY_WINDOW_FRAMES)
            if (rms < lowestRms) {
                lowestRms = rms
                bestStartFrame = start
            }
            if (rms > overallMaxRms) {
                overallMaxRms = rms
            }
        }

        // If a genuine energy valley exists (< 65% of max RMS in the 25s-30s band), split at the valley center
        val hasDistinctValley = bestStartFrame >= 0 && overallMaxRms > 0.0f && lowestRms < overallMaxRms * 0.65f
        return if (hasDistinctValley) {
            val splitIndex = (bestStartFrame + VALLEY_WINDOW_FRAMES / 2).coerceIn(1, utteranceFrames.size)
            emitSplitAtFrameIndex(
                splitFrameExclusive = splitIndex,
                overlapFrames = 0,
                reason = UtteranceCutReason.SOFT_VALLEY_SPLIT,
            )
        } else {
            // Constant energy right up to 30.0s -> force hard split with 300ms overlap buffer
            val overlapFrames = ((hardSplitOverlapMs + FRAME_DURATION_MS - 1) / FRAME_DURATION_MS).toInt()
            emitSplitAtFrameIndex(
                splitFrameExclusive = utteranceFrames.size,
                overlapFrames = overlapFrames,
                reason = UtteranceCutReason.HARD_MAX_SPLIT,
            )
        }
    }

    private fun emitSplitAtFrameIndex(
        splitFrameExclusive: Int,
        overlapFrames: Int,
        reason: UtteranceCutReason,
    ): VadUtteranceSegment {
        val samples = flattenFrames(utteranceFrames, splitFrameExclusive)
        val peak = peakSpeechProbability

        val carryStart = (splitFrameExclusive - overlapFrames).coerceIn(0, utteranceFrames.size)
        val carryOver = ArrayList<FloatArray>(utteranceFrames.size - carryStart + 64)
        for (i in carryStart until utteranceFrames.size) {
            carryOver.add(utteranceFrames[i])
        }

        utteranceFrames = carryOver
        preRollInjectedFrames = overlapFrames.coerceAtMost(utteranceFrames.size)
        // Maintain speech continuity across split so continuation does not drop leading words
        isTrackingUtterance = true
        speechFramesCount = (utteranceFrames.size - preRollInjectedFrames).coerceAtLeast(1)
        consecutiveSilenceFramesCount = 0
        peakSpeechProbability = speechThreshold

        return VadUtteranceSegment(
            samples = samples,
            durationMs = (samples.size * 1000L) / SAMPLE_RATE_HZ,
            cutReason = reason,
            peakProbability = peak,
        )
    }

    private fun activeNonPreRollDurationMs(): Long {
        val activeFrames = (utteranceFrames.size - preRollInjectedFrames).coerceAtLeast(0)
        return activeFrames * FRAME_DURATION_MS
    }

    private fun pushPreRollWindow(windowCopy: FloatArray) {
        if (preRollFramesCount <= 0) return
        windowCopy.copyInto(preRollRing[preRollWriteIndex])
        preRollWriteIndex = (preRollWriteIndex + 1) % preRollFramesCount
        if (preRollFilledCount < preRollFramesCount) {
            preRollFilledCount++
        }
    }

    private fun drainPreRollInto(dest: MutableList<FloatArray>): Int {
        if (preRollFilledCount == 0 || preRollFramesCount == 0) return 0
        val count = preRollFilledCount
        val oldestIndex = if (preRollFilledCount == preRollFramesCount) preRollWriteIndex else 0
        for (i in 0 until count) {
            val idx = (oldestIndex + i) % preRollFramesCount
            dest.add(preRollRing[idx].copyOf())
        }
        preRollWriteIndex = 0
        preRollFilledCount = 0
        return count
    }

    private fun seedPreRollFromTail(frames: List<FloatArray>) {
        preRollWriteIndex = 0
        preRollFilledCount = 0
        if (preRollFramesCount <= 0 || frames.isEmpty()) return
        val start = (frames.size - preRollFramesCount).coerceAtLeast(0)
        for (i in start until frames.size) {
            pushPreRollWindow(frames[i])
        }
    }

    private fun resetTrackingState(notifyListening: Boolean) {
        utteranceFrames.clear()
        preRollInjectedFrames = 0
        isTrackingUtterance = false
        speechFramesCount = 0
        consecutiveSilenceFramesCount = 0
        peakSpeechProbability = 0.0f
        hasNotifiedSpeechStart = false
        if (notifyListening) {
            onSpeechResetToListening()
        }
    }

    private fun flattenFrames(frames: List<FloatArray>, frameCount: Int): FloatArray {
        val clampedCount = frameCount.coerceIn(0, frames.size)
        val out = FloatArray(clampedCount * WINDOW_SAMPLES)
        var offset = 0
        for (i in 0 until clampedCount) {
            val frame = frames[i]
            frame.copyInto(out, destinationOffset = offset)
            offset += frame.size
        }
        return out
    }

    private fun computeWindowRms(
        frames: List<FloatArray>,
        startFrame: Int,
        windowFrameCount: Int,
    ): Float {
        var sumSq = 0.0
        var sampleCount = 0
        val endFrame = (startFrame + windowFrameCount).coerceAtMost(frames.size)
        for (f in startFrame until endFrame) {
            val arr = frames[f]
            for (s in arr) {
                sumSq += (s * s).toDouble()
            }
            sampleCount += arr.size
        }
        if (sampleCount == 0) return 0.0f
        return sqrt(sumSq / sampleCount.toDouble()).toFloat()
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val WINDOW_SAMPLES = 512 // 32ms @ 16kHz
        const val FRAME_DURATION_MS = 32L
        const val DEFAULT_SPEECH_THRESHOLD = 0.50f
        const val DEFAULT_PRE_ROLL_FRAMES = 13 // 13 * 32ms = 416ms (~400ms pre-roll)
        const val DEFAULT_MIN_SPEECH_MS = 300L
        const val DEFAULT_TRAILING_SILENCE_MS = 1_200L
        const val DEFAULT_POST_ROLL_PADDING_MS = 200L
        const val DEFAULT_SOFT_SPLIT_START_MS = 25_000L
        const val DEFAULT_HARD_SPLIT_MAX_MS = 30_000L
        const val DEFAULT_HARD_SPLIT_OVERLAP_MS = 300L

        private const val VALLEY_WINDOW_FRAMES = 5 // 5 * 32ms = 160ms RMS valley window
        private const val IMMEDIATE_VALLEY_RMS_THRESHOLD = 0.008f
        private const val INITIAL_UTTERANCE_FRAMES_CAPACITY = 256
    }
}
