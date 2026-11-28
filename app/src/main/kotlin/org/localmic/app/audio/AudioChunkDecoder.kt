package org.localmic.app.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decodes `.ogg` (Opus) or `.wav` audio chunks into normalized `16000 Hz` mono `FloatArray` (`[-1.0f, 1.0f]`)
 * required by `sherpa-onnx`.
 *
 * Uses `MediaExtractor` + `MediaCodec` + channel downmix + linear resampler (Android's Opus decoder
 * natively emits `48000 Hz` PCM even for `16000 Hz` streams, so deterministic resampling to `16000 Hz`
 * is essential). Also includes a direct RIFF/WAV fast-path and lossless WAV writer for Vault/Test IO.
 */
class AudioChunkDecoder(
    private val targetSampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
) {
    suspend fun decodeFile(file: File): FloatArray = withContext(Dispatchers.IO) {
        decodeFileBlocking(file)
    }

    fun decodeFileBlocking(file: File): FloatArray {
        require(file.isFile && file.length() > 0L) {
            "Audio file missing or empty: ${file.absolutePath}"
        }
        if (hasRiffWavHeader(file)) {
            return decodeRiffWavBlocking(file)
        }
        return decodeViaMediaCodecBlocking(file)
    }

    private fun decodeViaMediaCodecBlocking(file: File): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            check(audioTrackIndex >= 0 && trackFormat != null) {
                "No audio track found in ${file.absolutePath}"
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = requireNotNull(trackFormat.getString(MediaFormat.KEY_MIME))
            // Request PCM_16BIT output where supported
            trackFormat.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)

            var outputSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                targetSampleRateHz
            }
            var outputChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(trackFormat, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val monoSamples = FloatListBuffer(initialCapacity = targetSampleRateHz * 6)
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // Keep pumping
                    }

                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outputSampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outputChannels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            pcmEncoding = newFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }

                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && bufferInfo.size > 0 && outBuf != null) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            appendDecodedPcmAsMonoFloat(
                                buffer = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN),
                                channelCount = outputChannels,
                                pcmEncoding = pcmEncoding,
                                outMono = monoSamples,
                            )
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }

            val rawMono = monoSamples.toFloatArray()
            return resampleLinear(rawMono, outputSampleRate, targetSampleRateHz)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun decodeRiffWavBlocking(file: File): FloatArray {
        val bytes = file.readBytes()
        require(bytes.size >= 44) { "Invalid WAV file (too short): ${file.absolutePath}" }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        var audioFormatCode = 1
        var numChannels = 1
        var sampleRate = targetSampleRateHz
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        var cursor = 12
        while (cursor + 8 <= bytes.size) {
            val chunkId = String(bytes, cursor, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(cursor + 4).coerceAtLeast(0)
            val payloadStart = cursor + 8
            if (chunkId == "fmt " && payloadStart + 16 <= bytes.size) {
                audioFormatCode = buf.getShort(payloadStart).toInt() and 0xFFFF
                numChannels = (buf.getShort(payloadStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = buf.getInt(payloadStart + 4)
                bitsPerSample = (buf.getShort(payloadStart + 14).toInt() and 0xFFFF)
            } else if (chunkId == "data") {
                dataOffset = payloadStart
                dataSize = minOf(chunkSize, bytes.size - payloadStart)
                break
            }
            val paddedSize = chunkSize + (chunkSize and 1)
            cursor = payloadStart + paddedSize
        }

        check(dataOffset >= 0 && dataSize > 0) {
            "WAV data chunk missing in ${file.absolutePath}"
        }

        val slice = ByteBuffer.wrap(bytes, dataOffset, dataSize).order(ByteOrder.LITTLE_ENDIAN)
        val monoOut = FloatListBuffer(initialCapacity = dataSize / 2)
        val pcmEncoding = when {
            audioFormatCode == 3 && bitsPerSample == 32 -> AudioFormat.ENCODING_PCM_FLOAT
            bitsPerSample == 16 -> AudioFormat.ENCODING_PCM_16BIT
            else -> error("Unsupported WAV encoding: format=$audioFormatCode bits=$bitsPerSample")
        }
        appendDecodedPcmAsMonoFloat(slice, numChannels, pcmEncoding, monoOut)
        return resampleLinear(monoOut.toFloatArray(), sampleRate, targetSampleRateHz)
    }

    private fun appendDecodedPcmAsMonoFloat(
        buffer: ByteBuffer,
        channelCount: Int,
        pcmEncoding: Int,
        outMono: FloatListBuffer,
    ) {
        val channels = channelCount.coerceAtLeast(1)
        when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floatBuf = buffer.asFloatBuffer()
                while (floatBuf.remaining() >= channels) {
                    var sum = 0.0f
                    for (c in 0 until channels) {
                        val v = floatBuf.get()
                        sum += if (v.isFinite()) v else 0.0f
                    }
                    outMono.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }

            else -> {
                val shortBuf = buffer.asShortBuffer()
                while (shortBuf.remaining() >= channels) {
                    var sum = 0.0f
                    for (c in 0 until channels) {
                        sum += shortBuf.get() / 32768.0f
                    }
                    outMono.add((sum / channels).coerceIn(-1.0f, 1.0f))
                }
            }
        }
    }

    private fun hasRiffWavHeader(file: File): Boolean {
        if (file.length() < 12L) return false
        val header = ByteArray(12)
        val read = FileInputStream(file).use { it.read(header) }
        if (read < 12) return false
        val riff = String(header, 0, 4, Charsets.US_ASCII)
        val wave = String(header, 8, 4, Charsets.US_ASCII)
        return riff == "RIFF" && wave == "WAVE"
    }

    private class FloatListBuffer(initialCapacity: Int) {
        private var array = FloatArray(initialCapacity.coerceAtLeast(256))
        private var size = 0

        fun add(value: Float) {
            if (size == array.size) {
                array = array.copyOf(array.size * 2)
            }
            array[size++] = value
        }

        fun toFloatArray(): FloatArray = array.copyOf(size)
    }

    companion object {
        const val TARGET_SAMPLE_RATE_HZ = 16_000
        private const val CODEC_TIMEOUT_US = 10_000L

        /**
         * Linear resampler with boxcar anti-aliasing when downsampling (e.g. `48kHz -> 16kHz` integer 3:1
         * decimation from Android's Opus decoder) so speech formants remain crystal clear for ASR.
         */
        fun resampleLinear(
            input: FloatArray,
            sourceSampleRateHz: Int,
            targetSampleRateHz: Int = TARGET_SAMPLE_RATE_HZ,
        ): FloatArray {
            if (input.isEmpty() || sourceSampleRateHz <= 0 || targetSampleRateHz <= 0) {
                return FloatArray(0)
            }
            if (sourceSampleRateHz == targetSampleRateHz) {
                return FloatArray(input.size) { idx ->
                    val v = input[idx]
                    if (v.isFinite()) v.coerceIn(-1.0f, 1.0f) else 0.0f
                }
            }

            // Fast exact integer downsampling (e.g., 48000 -> 16000 ratio = 3)
            if (sourceSampleRateHz > targetSampleRateHz && sourceSampleRateHz % targetSampleRateHz == 0) {
                val factor = sourceSampleRateHz / targetSampleRateHz
                val outLength = input.size / factor
                return FloatArray(outLength) { outIdx ->
                    val base = outIdx * factor
                    var sum = 0.0f
                    for (k in 0 until factor) {
                        val v = input[base + k]
                        sum += if (v.isFinite()) v else 0.0f
                    }
                    (sum / factor).coerceIn(-1.0f, 1.0f)
                }
            }

            val ratio = sourceSampleRateHz.toDouble() / targetSampleRateHz.toDouble()
            val outLength = ((input.size.toDouble() / ratio).roundToInt()).coerceAtLeast(1)
            val lastIdx = input.size - 1
            return FloatArray(outLength) { outIdx ->
                val srcPos = outIdx * ratio
                val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
                val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
                val frac = (srcPos - idx0).toFloat()
                val s0 = input[idx0].let { if (it.isFinite()) it else 0.0f }
                val s1 = input[idx1].let { if (it.isFinite()) it else 0.0f }
                (s0 + (s1 - s0) * frac).coerceIn(-1.0f, 1.0f)
            }
        }

        /**
         * Writes lossless `16kHz` mono `PCM_16BIT` RIFF/WAV file (used by Pro Audio Vault WAV mode and tests).
         */
        fun writePcm16kMonoWavBlocking(pcm16k: FloatArray, outputFile: File): File {
            outputFile.parentFile?.mkdirs()
            val pcmDataBytes = pcm16k.size * 2
            val totalRiffChunkSize = 36 + pcmDataBytes
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(totalRiffChunkSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM fmt chunk size
                putShort(1) // PCM = 1
                putShort(1) // Mono = 1
                putInt(TARGET_SAMPLE_RATE_HZ)
                putInt(TARGET_SAMPLE_RATE_HZ * 2) // byteRate
                putShort(2) // blockAlign
                putShort(16) // bitsPerSample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcmDataBytes)
            }

            FileOutputStream(outputFile).use { out ->
                out.write(header.array())
                val chunkBuf = ByteArrayOutputStream(8192)
                val shortBuf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN)
                var idx = 0
                while (idx < pcm16k.size) {
                    shortBuf.clear()
                    val end = minOf(idx + 2048, pcm16k.size)
                    for (i in idx until end) {
                        val clamped = pcm16k[i].let { if (it.isFinite()) it.coerceIn(-1.0f, 1.0f) else 0.0f }
                        val s = (clamped * 32767.0f).roundToInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                            .toShort()
                        shortBuf.putShort(s)
                    }
                    out.write(shortBuf.array(), 0, shortBuf.position())
                    idx = end
                }
                chunkBuf.reset()
                out.fd.sync()
            }
            return outputFile
        }
    }
}
