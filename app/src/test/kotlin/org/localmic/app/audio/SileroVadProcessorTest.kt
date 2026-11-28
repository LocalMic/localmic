package org.localmic.app.audio

import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SileroVadProcessorTest {

    private fun makeConstantWindow(marker: Float): FloatArray {
        return FloatArray(SileroVadProcessor.WINDOW_SAMPLES) { marker }
    }

    private fun makeSineWindow(amplitude: Float, freqHz: Double = 440.0): FloatArray {
        return FloatArray(SileroVadProcessor.WINDOW_SAMPLES) { idx ->
            (amplitude * sin(2.0 * PI * freqHz * idx / SileroVadProcessor.SAMPLE_RATE_HZ)).toFloat()
        }
    }

    @Test
    fun prepends400msPreRollCircularBuffer_andCutsAfter1200msSilenceWith200msPostRoll() = runTest {
        var nextProb = 0.05f
        var speechTriggerCount = 0
        var listeningResetCount = 0

        val vad = SileroVadProcessor(
            probabilityScorer = { nextProb },
            onSpeechTriggered = { speechTriggerCount++ },
            onSpeechResetToListening = { listeningResetCount++ },
        )

        // Feed 20 frames (640ms) of silence tagged with frame indices 1..20
        // Ring buffer capacity is 13 frames (416ms -> ~400ms), so frames 8..20 must be retained.
        for (frameIdx in 1..20) {
            val out = vad.processWindow(makeConstantWindow(frameIdx / 100.0f))
            assertNull(out)
        }
        assertFalse(vad.isInSpeech)

        // Feed 15 frames (480ms >= 300ms min speech) of active speech tagged 0.90f
        nextProb = 0.85f
        for (i in 1..15) {
            assertNull(vad.processWindow(makeConstantWindow(0.90f)))
        }
        assertTrue(vad.isInSpeech)
        assertEquals(1, speechTriggerCount)

        // Feed 37 frames (1184ms < 1200ms) of trailing silence -> must NOT cut yet
        nextProb = 0.10f
        for (i in 1..37) {
            assertNull(vad.processWindow(makeConstantWindow(0.01f)))
        }
        assertTrue(vad.isInSpeech)

        // 38th silence frame crosses 1216ms >= 1200ms -> emits utterance!
        val segment = vad.processWindow(makeConstantWindow(0.01f))
        assertNotNull(segment)
        requireNotNull(segment)
        assertFalse(vad.isInSpeech)
        assertEquals(1, listeningResetCount)
        assertEquals(UtteranceCutReason.TRAILING_SILENCE, segment.cutReason)

        // Verify leading frame is frame #8 (0.08f) from the 13-frame (416ms) pre-roll ring buffer
        assertEquals(0.08f, segment.samples[0], 1e-4f)
        // 13 pre-roll + 15 speech + (38 - 31 trimmed = 7 post-roll frames ~224ms) = 35 frames
        val expectedSamples = 35 * SileroVadProcessor.WINDOW_SAMPLES
        assertEquals(expectedSamples, segment.samples.size)
    }

    @Test
    fun filtersTransientSpikesShorterThan300ms() = runTest {
        var nextProb = 0.90f
        val vad = SileroVadProcessor(probabilityScorer = { nextProb })

        // 8 frames = 256ms (< 300ms min speech filter)
        repeat(8) {
            assertNull(vad.processWindow(makeSineWindow(0.4f)))
        }

        // Followed by >1200ms silence -> discarded, returns null
        nextProb = 0.02f
        repeat(40) {
            assertNull(vad.processWindow(makeSineWindow(0.001f)))
        }
        assertFalse(vad.isInSpeech)
    }

    @Test
    fun softSplitsBetween25sAnd30sAtLowest160msRmsValley_andHardSplitsAt30sWith300msOverlap() = runTest {
        val vad = SileroVadProcessor(probabilityScorer = { 0.92f })

        // 1) Continuous loud speech up to 25.6s, then a quiet breath dip (5 frames = 160ms)
        val framesBeforeValley = 800 // 800 * 32ms = 25_600ms (> 25.0s)
        repeat(framesBeforeValley) {
            assertNull(vad.processWindow(makeSineWindow(0.50f)))
        }

        var softSplit: VadUtteranceSegment? = null
        repeat(5) {
            val res = vad.processWindow(makeSineWindow(0.002f))
            if (res != null) softSplit = res
        }
        assertNotNull(softSplit)
        assertEquals(UtteranceCutReason.SOFT_VALLEY_SPLIT, softSplit?.cutReason)
        assertTrue(softSplit!!.durationMs in 25_000L..26_000L)

        // 2) Reset and feed constant high-RMS energy with zero valleys all the way to 30.0s
        vad.reset()
        var hardSplit: VadUtteranceSegment? = null
        var framesFed = 0
        while (hardSplit == null && framesFed < 1_000) {
            hardSplit = vad.processWindow(makeConstantWindow(0.45f + (framesFed % 2) * 0.001f))
            framesFed++
        }
        assertNotNull(hardSplit)
        assertEquals(UtteranceCutReason.HARD_MAX_SPLIT, hardSplit?.cutReason)
        assertTrue(hardSplit!!.durationMs >= 30_000L)
        assertTrue(vad.isInSpeech)

        // Flush remaining overlap buffer (10 frames = 320ms >= 300ms overlap)
        val overlapFlush = vad.flushActiveUtterance(minFlushDurationMs = 0L)
        // Feed 10 more speech frames so minSpeechMs (300ms) is satisfied, then verify overlap survived
        vad.reset()
        var secondHardSplit: VadUtteranceSegment? = null
        var idx = 0
        while (secondHardSplit == null) {
            secondHardSplit = vad.processWindow(makeConstantWindow(0.40f))
            idx++
        }
        repeat(10) { vad.processWindow(makeConstantWindow(0.40f)) }
        val continuation = vad.flushActiveUtterance()
        assertNotNull(continuation)
        // 10 overlap frames (320ms) + 10 new frames (320ms) = 20 frames (640ms)
        assertEquals(20 * SileroVadProcessor.WINDOW_SAMPLES, continuation!!.samples.size)
        assertNull(overlapFlush)
    }
}
