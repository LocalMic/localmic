package org.localmic.app.routing

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class MarkdownAppendRequest(
    val utteranceId: String,
    val capturedAtEpochMs: Long,
    val routedBody: String,
    val prefixTag: String? = null,
    val includeAudioLink: Boolean = false,
    val audioFilePath: String? = null,
)

/**
 * Appends timestamped utterance entries (`YYYY-MM-DD.md`) into a user-selected Storage Access
 * Framework (`ACTION_OPEN_DOCUMENT_TREE`) Markdown vault folder (Obsidian, Logseq, Syncthing).
 *
 * Includes idempotency markers (`<!-- localmic:<utteranceId> -->`) so outbox retries never
 * produce duplicate bullets, and supports `file://` directory URIs for deterministic JVM/Robolectric tests.
 */
class MarkdownFolderDestination(
    private val context: Context,
    private val zoneIdProvider: () -> ZoneId = { ZoneId.systemDefault() },
) {

    suspend fun appendEntry(
        treeUriString: String,
        request: MarkdownAppendRequest,
    ): DestinationDeliveryResult = withContext(Dispatchers.IO) {
        if (treeUriString.isBlank()) {
            return@withContext DestinationDeliveryResult.PermanentFailure("Markdown folder URI is blank")
        }
        val parsedUri = runCatching { treeUriString.trim().toUri() }.getOrNull()
            ?: return@withContext DestinationDeliveryResult.PermanentFailure("Malformed folder URI: $treeUriString")

        val zone = zoneIdProvider()
        val zonedTime = Instant.ofEpochMilli(request.capturedAtEpochMs).atZone(zone)
        val dateTitle = zonedTime.format(DATE_FORMATTER)
        val fileName = "$dateTitle.md"
        val clockLabel = zonedTime.format(TIME_FORMATTER)

        appendMutex.withLock {
            try {
                if (parsedUri.scheme.equals("file", ignoreCase = true)) {
                    appendToFileDirectory(
                        dirUri = parsedUri,
                        dateTitle = dateTitle,
                        fileName = fileName,
                        clockLabel = clockLabel,
                        request = request,
                    )
                } else {
                    appendToSafTree(
                        treeUri = parsedUri,
                        dateTitle = dateTitle,
                        fileName = fileName,
                        clockLabel = clockLabel,
                        request = request,
                    )
                }
            } catch (sec: SecurityException) {
                DestinationDeliveryResult.PermanentFailure(
                    reason = "SAF permission revoked: ${sec.message ?: "re-select folder"}",
                )
            } catch (err: Throwable) {
                DestinationDeliveryResult.RetryableFailure(
                    reason = "${err.javaClass.simpleName}: ${err.message ?: "Markdown write error"}",
                )
            }
        }
    }

    private fun appendToFileDirectory(
        dirUri: Uri,
        dateTitle: String,
        fileName: String,
        clockLabel: String,
        request: MarkdownAppendRequest,
    ): DestinationDeliveryResult {
        val rootPath = dirUri.path
            ?: return DestinationDeliveryResult.PermanentFailure("Missing file URI path")
        val rootDir = File(rootPath)
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            return DestinationDeliveryResult.RetryableFailure("Unable to create directory: $rootPath")
        }

        val relativeAudioLink = maybeCopyAudioToLocalDir(rootDir, request)
        val formattedLine = formatMarkdownEntryLine(
            clockLabel = clockLabel,
            request = request,
            relativeAudioPath = relativeAudioLink,
        )
        val idempotencyMarker = buildIdempotencyMarker(request.utteranceId)
        val targetFile = File(rootDir, fileName)

        if (targetFile.exists()) {
            val existing = targetFile.readText(StandardCharsets.UTF_8)
            if (existing.contains(idempotencyMarker)) {
                return DestinationDeliveryResult.Delivered("Idempotent ($fileName)")
            }
            val prefixNewline = if (existing.isEmpty() || existing.endsWith("\n")) "" else "\n"
            targetFile.appendText("$prefixNewline$formattedLine", StandardCharsets.UTF_8)
        } else {
            val initial = "# $dateTitle\n\n$formattedLine"
            targetFile.writeText(initial, StandardCharsets.UTF_8)
        }
        return DestinationDeliveryResult.Delivered(fileName)
    }

    private fun appendToSafTree(
        treeUri: Uri,
        dateTitle: String,
        fileName: String,
        clockLabel: String,
        request: MarkdownAppendRequest,
    ): DestinationDeliveryResult {
        val treeDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: return DestinationDeliveryResult.PermanentFailure("Unable to resolve SAF tree URI")

        if (!treeDoc.canWrite()) {
            return DestinationDeliveryResult.PermanentFailure("SAF folder is not writable")
        }

        val relativeAudioLink = maybeCopyAudioToSafTree(treeDoc, request)
        val formattedLine = formatMarkdownEntryLine(
            clockLabel = clockLabel,
            request = request,
            relativeAudioPath = relativeAudioLink,
        )
        val idempotencyMarker = buildIdempotencyMarker(request.utteranceId)
        val resolver = context.contentResolver

        val existingDoc = findMarkdownFile(treeDoc, fileName)
        if (existingDoc == null) {
            val createdDoc = treeDoc.createFile(MARKDOWN_MIME_TYPE, fileName)
                ?: treeDoc.createFile("text/plain", fileName)
                ?: return DestinationDeliveryResult.RetryableFailure("Failed to create $fileName in SAF folder")

            val initialBytes = "# $dateTitle\n\n$formattedLine".toByteArray(StandardCharsets.UTF_8)
            val stream = resolver.openOutputStream(createdDoc.uri, "wt")
                ?: resolver.openOutputStream(createdDoc.uri)
                ?: return DestinationDeliveryResult.RetryableFailure("Unable to open output stream for $fileName")
            stream.use { out ->
                out.write(initialBytes)
                out.flush()
            }
            return DestinationDeliveryResult.Delivered(createdDoc.name ?: fileName)
        }

        val existingText = resolver.openInputStream(existingDoc.uri)?.use { input ->
            input.readBytes().toString(StandardCharsets.UTF_8)
        }.orEmpty()

        if (existingText.contains(idempotencyMarker)) {
            return DestinationDeliveryResult.Delivered("Idempotent (${existingDoc.name ?: fileName})")
        }

        val prefixNewline = if (existingText.isEmpty() || existingText.endsWith("\n")) "" else "\n"
        val deltaBytes = "$prefixNewline$formattedLine".toByteArray(StandardCharsets.UTF_8)

        // Prefer atomic append ("wa") on ExternalStorageProvider; fall back to full rewrite ("wt")
        // for custom DocumentsProviders that reject append mode.
        val appendedViaWa = runCatching {
            resolver.openOutputStream(existingDoc.uri, "wa")?.use { out ->
                out.write(deltaBytes)
                out.flush()
                true
            } ?: false
        }.getOrDefault(false)

        if (!appendedViaWa) {
            val combinedBytes = (existingText + prefixNewline + formattedLine).toByteArray(StandardCharsets.UTF_8)
            val rewriteStream = resolver.openOutputStream(existingDoc.uri, "wt")
                ?: resolver.openOutputStream(existingDoc.uri)
                ?: return DestinationDeliveryResult.RetryableFailure("Unable to write to $fileName")
            rewriteStream.use { out ->
                out.write(combinedBytes)
                out.flush()
            }
        }

        return DestinationDeliveryResult.Delivered(existingDoc.name ?: fileName)
    }

    private fun findMarkdownFile(treeDoc: DocumentFile, fileName: String): DocumentFile? {
        treeDoc.findFile(fileName)?.let { return it }
        val baseWithoutExt = fileName.removeSuffix(".md")
        return treeDoc.listFiles().firstOrNull { candidate ->
            val name = candidate.name ?: return@firstOrNull false
            name.equals(fileName, ignoreCase = true) || name.equals("$baseWithoutExt.md.txt", ignoreCase = true)
        }
    }

    private fun maybeCopyAudioToLocalDir(rootDir: File, request: MarkdownAppendRequest): String? {
        if (!request.includeAudioLink) return null
        val srcFile = request.audioFilePath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
            ?: return null
        val audioDir = File(rootDir, AUDIO_SUBFOLDER_NAME).apply { mkdirs() }
        val dstFile = File(audioDir, srcFile.name)
        if (!dstFile.exists() || dstFile.length() != srcFile.length()) {
            srcFile.copyTo(dstFile, overwrite = true)
        }
        return "$AUDIO_SUBFOLDER_NAME/${dstFile.name}"
    }

    private fun maybeCopyAudioToSafTree(treeDoc: DocumentFile, request: MarkdownAppendRequest): String? {
        if (!request.includeAudioLink) return null
        val srcFile = request.audioFilePath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
            ?: return null

        return runCatching {
            val audioDir = treeDoc.findFile(AUDIO_SUBFOLDER_NAME)?.takeIf { it.isDirectory }
                ?: treeDoc.createDirectory(AUDIO_SUBFOLDER_NAME)
                ?: return@runCatching null
            val mime = if (srcFile.extension.equals("wav", ignoreCase = true)) "audio/wav" else "audio/ogg"
            val targetDoc = audioDir.findFile(srcFile.name)
                ?: audioDir.createFile(mime, srcFile.name)
                ?: return@runCatching null
            context.contentResolver.openOutputStream(targetDoc.uri, "wt")?.use { out ->
                srcFile.inputStream().buffered().use { input -> input.copyTo(out) }
                out.flush()
            }
            val actualName = targetDoc.name ?: srcFile.name
            "$AUDIO_SUBFOLDER_NAME/$actualName"
        }.getOrNull()
    }

    companion object {
        const val MARKDOWN_MIME_TYPE = "text/markdown"
        const val AUDIO_SUBFOLDER_NAME = "audio"

        private val appendMutex = Mutex()
        private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)

        fun buildIdempotencyMarker(utteranceId: String): String = "<!-- localmic:$utteranceId -->"

        fun formatMarkdownEntryLine(
            clockLabel: String,
            request: MarkdownAppendRequest,
            relativeAudioPath: String? = null,
        ): String {
            val normalizedBody = request.routedBody
                .trim()
                .replace("\r\n", " ")
                .replace('\n', ' ')
            val tagBadge = request.prefixTag
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { "[#${it.lowercase(Locale.US)}] " }
                .orEmpty()
            val audioSuffix = relativeAudioPath
                ?.takeIf { it.isNotBlank() }
                ?.let { " ([audio]($it))" }
                .orEmpty()
            val marker = buildIdempotencyMarker(request.utteranceId)
            return "- **[$clockLabel]** $tagBadge$normalizedBody$audioSuffix $marker\n"
        }

        fun takePersistableTreePermission(context: Context, treeUri: Uri) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        }

        fun hasPersistedReadWritePermission(context: Context, treeUriString: String): Boolean {
            if (treeUriString.isBlank()) return false
            val parsed = runCatching { treeUriString.trim().toUri() }.getOrNull() ?: return false
            if (parsed.scheme.equals("file", ignoreCase = true)) {
                return parsed.path?.let { File(it).canWrite() } ?: false
            }
            return context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == parsed && perm.isReadPermission && perm.isWritePermission
            }
        }

        fun resolveDisplayLabel(context: Context, treeUriString: String): String {
            if (treeUriString.isBlank()) return "NOT CONFIGURED"
            val parsed = runCatching { treeUriString.trim().toUri() }.getOrNull()
                ?: return treeUriString
            if (parsed.scheme.equals("file", ignoreCase = true)) {
                return parsed.path ?: treeUriString
            }
            val docName = runCatching { DocumentFile.fromTreeUri(context, parsed)?.name }.getOrNull()
            return docName?.takeIf { it.isNotBlank() } ?: parsed.lastPathSegment ?: treeUriString
        }
    }
}
