package org.localmic.app.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.localmic.app.R
import org.localmic.app.asr.AsrEngineActor
import org.localmic.app.asr.ModelManager
import org.localmic.app.asr.SherpaOfflineTranscriber
import org.localmic.app.audio.AudioChunkDecoder

/**
 * Formats transcripts into Utilitarian Blueprint `.txt` / `.md` exports, constructs
 * `FileProvider`-backed Android Share Sheet Intents (`FLAG_GRANT_READ_URI_PERMISSION`),
 * and executes Pro Audio Vault 1-tap re-transcription across models.
 */
class TranscriptExporter(
    context: Context,
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) {
    private val appContext: Context = context.applicationContext

    fun formatAsTxt(items: List<TranscriptEntity>): String {
        if (items.isEmpty()) return ""
        return buildString {
            items.forEachIndexed { index, item ->
                val zdt = Instant.ofEpochMilli(item.createdAtEpochMs).atZone(zoneId)
                val datePart = DATE_FORMATTER.format(zdt)
                val timePart = TIME_FORMATTER.format(zdt)
                val durationSec = String.format(Locale.US, "%.2fs", item.durationMs / 1000.0f)
                val rtfFormatted = String.format(Locale.US, "%.2f", item.rtf)

                append('[')
                append(timePart)
                append("] ")
                append(datePart)
                append(" | ")
                append(item.captureMode)
                append(" | ")
                append(item.modelId)
                append(" | ")
                append(durationSec)
                append(" | RTF ")
                append(rtfFormatted)
                append('\n')
                append(item.text.trim())
                if (index < items.lastIndex) {
                    append("\n\n")
                } else {
                    append('\n')
                }
            }
        }
    }

    fun formatAsMarkdown(items: List<TranscriptEntity>): String {
        return buildString {
            append("# LOCALMIC TRANSCRIPT EXPORT\n")
            if (items.isEmpty()) {
                append("\n_No transcripts available._\n")
                return@buildString
            }
            for (item in items) {
                val zdt = Instant.ofEpochMilli(item.createdAtEpochMs).atZone(zoneId)
                val datePart = DATE_FORMATTER.format(zdt)
                val timePart = TIME_FORMATTER.format(zdt)
                val durationSec = String.format(Locale.US, "%.2fs", item.durationMs / 1000.0f)
                val rtfFormatted = String.format(Locale.US, "%.2f", item.rtf)

                append("\n## [")
                append(timePart)
                append("] ")
                append(datePart)
                append('\n')
                append("- `ID`: `").append(item.id).append("`\n")
                append("- `MODE`: `").append(item.captureMode)
                append("` | `MODEL`: `").append(item.modelId)
                append("` | `DURATION`: `").append(durationSec)
                append("` | `RTF`: `").append(rtfFormatted).append("`\n\n")
                append(item.text.trim())
                append('\n')
            }
        }
    }

    fun createShareTextIntent(item: TranscriptEntity): Intent {
        val zdt = Instant.ofEpochMilli(item.createdAtEpochMs).atZone(zoneId)
        val timeStamp = TIME_FORMATTER.format(zdt)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = MIME_TEXT_PLAIN
            putExtra(Intent.EXTRA_SUBJECT, "LocalMic [$timeStamp]")
            putExtra(Intent.EXTRA_TEXT, item.text)
        }
        return Intent.createChooser(
            sendIntent,
            appContext.getString(R.string.share_transcript_chooser_title),
        )
    }

    fun createShareFileIntent(
        items: List<TranscriptEntity>,
        asMarkdown: Boolean = true,
    ): Intent {
        val exportsDir = File(appContext.cacheDir, EXPORTS_DIR_NAME).apply { mkdirs() }
        val extension = if (asMarkdown) "md" else "txt"
        val mimeType = if (asMarkdown) MIME_TEXT_MARKDOWN else MIME_TEXT_PLAIN
        val content = if (asMarkdown) formatAsMarkdown(items) else formatAsTxt(items)

        val fileName = "localmic_export_${System.currentTimeMillis()}.$extension"
        val exportFile = File(exportsDir, fileName)
        exportFile.writeText(content, Charsets.UTF_8)

        val authority = "${appContext.packageName}$FILE_PROVIDER_SUFFIX"
        val uri = FileProvider.getUriForFile(appContext, authority, exportFile)
        val clip = ClipData.newRawUri(fileName, uri)

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return Intent.createChooser(
            sendIntent,
            appContext.getString(R.string.share_transcript_chooser_title),
        ).apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun createShareAudioVaultIntent(item: TranscriptEntity): Intent? {
        val vaultPath = item.audioVaultPath ?: return null
        val vaultFile = File(vaultPath)
        if (!vaultFile.isFile || vaultFile.length() <= 0L) {
            return null
        }

        val isWav = item.audioFormat.equals("wav", ignoreCase = true) ||
            vaultFile.extension.equals("wav", ignoreCase = true)
        val mimeType = if (isWav) MIME_AUDIO_WAV else MIME_AUDIO_OGG

        val authority = "${appContext.packageName}$FILE_PROVIDER_SUFFIX"
        val uri = FileProvider.getUriForFile(appContext, authority, vaultFile)
        val clip = ClipData.newRawUri(vaultFile.name, uri)

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        return Intent.createChooser(
            sendIntent,
            appContext.getString(R.string.share_audio_chooser_title),
        ).apply {
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    suspend fun retranscribeVaultItem(
        item: TranscriptEntity,
        targetModelId: String,
        decoder: AudioChunkDecoder,
        engineActor: AsrEngineActor,
        modelManager: ModelManager,
        transcriptDao: TranscriptDao,
    ): TranscriptEntity = withContext(Dispatchers.Default) {
        val path = requireNotNull(item.audioVaultPath) {
            "Cannot re-transcribe item ${item.id}: audioVaultPath is null"
        }
        val audioFile = File(path)
        require(audioFile.isFile && audioFile.length() > 0L) {
            "Audio Vault file missing or empty: ${audioFile.absolutePath}"
        }

        val pcm16k = decoder.decodeFile(audioFile)
        val result = SherpaOfflineTranscriber(
            engineActor = engineActor,
            modelManager = modelManager,
            modelId = targetModelId,
        ).transcribe(pcm16k)

        val trimmed = result.text.trim()
        val updated = item.copy(
            text = trimmed,
            cleanText = trimmed,
            modelId = result.modelId,
            inferenceMs = result.inferenceMs,
            rtf = result.rtf,
        )
        transcriptDao.upsert(updated)
        updated
    }

    companion object {
        const val EXPORTS_DIR_NAME = "exports"
        const val FILE_PROVIDER_SUFFIX = ".fileprovider"

        private const val MIME_TEXT_PLAIN = "text/plain"
        private const val MIME_TEXT_MARKDOWN = "text/markdown"
        private const val MIME_AUDIO_OGG = "audio/ogg"
        private const val MIME_AUDIO_WAV = "audio/wav"

        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
        private val TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }
}
