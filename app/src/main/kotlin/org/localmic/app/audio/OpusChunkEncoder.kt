package org.localmic.app.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class EncodedAudioChunk(
    val file: File,
    val durationMs: Long,
    val sizeBytes: Long,
    val sampleRateHz: Int = OpusChunkEncoder.SAMPLE_RATE_HZ,
    val bitrateBps: Int = OpusChunkEncoder.DEFAULT_BITRATE_BPS,
)

/**
 * Encodes normalized `16kHz` mono PCM (`FloatArray` or `ShortArray`) into `OGG/Opus` (`24 kbps`)
 * using hardware/platform `MediaCodec` (`MIMETYPE_AUDIO_OPUS`) + `MediaMuxer` (`MUXER_OUTPUT_OGG`).
 */
class OpusChunkEncoder(
    private val sampleRateHz: Int = SAMPLE_RATE_HZ,
    private val bitrateBps: Int = DEFAULT_BITRATE_BPS,
) {
    suspend fun encodePcmFloatToOgg(
        pcm16k: FloatArray,
        outputFile: File,
    ): EncodedAudioChunk = withContext(Dispatchers.IO) {
        val shorts = ShortArray(pcm16k.size) { idx ->
            val v = pcm16k[idx].let { if (it.isFinite()) it.coerceIn(-1.0f, 1.0f) else 0.0f }
            (v * 32767.0f).roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        encodePcmShortToOggBlocking(shorts, outputFile)
    }

    suspend fun encodePcmShortToOgg(
        pcm16k: ShortArray,
        outputFile: File,
    ): EncodedAudioChunk = withContext(Dispatchers.IO) {
        encodePcmShortToOggBlocking(pcm16k, outputFile)
    }

    fun encodePcmShortToOggBlocking(
        pcm16k: ShortArray,
        outputFile: File,
    ): EncodedAudioChunk {
        require(pcm16k.isNotEmpty()) { "Cannot encode empty PCM buffer to OGG/Opus" }
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) {
            outputFile.delete()
        }

        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_OPUS,
            sampleRateHz,
            CHANNEL_COUNT_MONO,
        ).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
            val bufferInfo = MediaCodec.BufferInfo()

            var sampleCursor = 0
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                        if (inputBuffer != null) {
                            inputBuffer.clear()
                            if (sampleCursor >= pcm16k.size) {
                                val ptsUs = (sampleCursor * 1_000_000L) / sampleRateHz
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    ptsUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                val maxSamplesFit = (inputBuffer.remaining() / 2)
                                    .coerceAtMost(FRAME_SAMPLES_20MS)
                                val count = minOf(maxSamplesFit, pcm16k.size - sampleCursor)
                                val tempBytes = ByteBuffer
                                    .allocate(count * 2)
                                    .order(ByteOrder.LITTLE_ENDIAN)
                                for (i in 0 until count) {
                                    tempBytes.putShort(pcm16k[sampleCursor + i])
                                }
                                tempBytes.flip()
                                inputBuffer.put(tempBytes)
                                val ptsUs = (sampleCursor * 1_000_000L) / sampleRateHz
                                sampleCursor += count
                                codec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    count * 2,
                                    ptsUs,
                                    0,
                                )
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // Continue draining/feeding
                    }

                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxerStarted) { "Opus encoder output format changed after muxer started" }
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }

                    outIndex >= 0 -> {
                        val encodedBuffer = codec.getOutputBuffer(outIndex)
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && bufferInfo.size > 0 && encodedBuffer != null) {
                            if (!muxerStarted) {
                                trackIndex = muxer.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                            encodedBuffer.position(bufferInfo.offset)
                            encodedBuffer.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, encodedBuffer, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            if (muxer != null) {
                if (muxerStarted) {
                    runCatching { muxer.stop() }
                }
                runCatching { muxer.release() }
            }
        }

        val durationMs = (pcm16k.size * 1000L) / sampleRateHz
        return EncodedAudioChunk(
            file = outputFile,
            durationMs = durationMs,
            sizeBytes = outputFile.length(),
            sampleRateHz = sampleRateHz,
            bitrateBps = bitrateBps,
        )
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val DEFAULT_BITRATE_BPS = 24_000 // 24 kbps (~10 MB per speech hour)
        private const val CHANNEL_COUNT_MONO = 1
        private const val FRAME_SAMPLES_20MS = 320 // 20ms @ 16kHz
        private const val MAX_INPUT_BYTES = 16 * 1024
        private const val CODEC_TIMEOUT_US = 10_000L
    }
}
