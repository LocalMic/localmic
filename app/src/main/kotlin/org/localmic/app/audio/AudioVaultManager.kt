package org.localmic.app.audio

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.localmic.app.billing.EntitlementRepository
import org.localmic.app.billing.ProFeature

enum class VaultAudioFormat(val extension: String) {
    OGG_OPUS("ogg"),
    WAV_PCM16("wav"),
}

enum class VaultRetentionTtl(val days: Int?) {
    DAYS_7(7),
    DAYS_30(30),
    DAYS_90(90),
    UNLIMITED(null),
}

data class VaultRetentionPolicy(
    val ttl: VaultRetentionTtl = VaultRetentionTtl.DAYS_30,
    val maxStorageBytes: Long = DEFAULT_MAX_VAULT_BYTES, // 2 GB default cap
    val preferredFormat: VaultAudioFormat = VaultAudioFormat.OGG_OPUS,
) {
    companion object {
        const val BYTES_PER_GB = 1024L * 1024L * 1024L
        const val DEFAULT_MAX_VAULT_BYTES = 2L * BYTES_PER_GB
    }
}

sealed interface CommittedUtteranceAudio {
    data object DeletedEphemeral : CommittedUtteranceAudio

    data class PersistedInVault(
        val file: File,
        val format: VaultAudioFormat,
        val sizeBytes: Long,
    ) : CommittedUtteranceAudio
}

data class VaultPruneReport(
    val deletedExpiredCount: Int,
    val deletedQuotaCount: Int,
    val deletedOrphanCacheCount: Int,
    val remainingVaultBytes: Long,
)

/**
 * Enforces Open-Core audio storage rules:
 * - **Free Tier:** Speech chunks live strictly in `cacheDir/ephemeral_audio/` during transcription
 *   and are immediately purged upon transcript commit (plus swept for stale orphans).
 * - **Pro Tier (`RAW_AUDIO_VAULT`):** Persists VAD-trimmed speech chunks (`24 kbps OGG/Opus` or
 *   lossless `16kHz WAV`) inside `filesDir/audio_vault/` with deterministic TTL (`7d`, `30d`,
 *   `90d`, `Unlimited`) and configurable GB quota pruning (oldest-first).
 */
class AudioVaultManager(
    private val cacheRootDir: File,
    private val filesRootDir: File,
    private val entitlementRepository: EntitlementRepository,
    private val opusEncoder: OpusChunkEncoder = OpusChunkEncoder(),
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(
        context: Context,
        entitlementRepository: EntitlementRepository,
        opusEncoder: OpusChunkEncoder = OpusChunkEncoder(),
        clockEpochMs: () -> Long = { System.currentTimeMillis() },
    ) : this(
        cacheRootDir = context.applicationContext.cacheDir,
        filesRootDir = context.applicationContext.filesDir,
        entitlementRepository = entitlementRepository,
        opusEncoder = opusEncoder,
        clockEpochMs = clockEpochMs,
    )

    val ephemeralCacheDir: File = File(cacheRootDir, EPHEMERAL_DIR_NAME)
    val vaultDir: File = File(filesRootDir, VAULT_DIR_NAME)

    internal fun nowEpochMs(): Long = clockEpochMs()

    fun createEphemeralChunkFile(
        utteranceId: String,
        extension: String = VaultAudioFormat.OGG_OPUS.extension,
    ): File {
        ephemeralCacheDir.mkdirs()
        val safeId = sanitizeId(utteranceId)
        return File(ephemeralCacheDir, "$safeId.$extension")
    }

    /**
     * Writes an incoming VAD utterance directly into ephemeral `cacheDir` while ASR runs.
     */
    suspend fun stageEphemeralUtterance(
        utteranceId: String,
        pcm16k: FloatArray,
        format: VaultAudioFormat = VaultAudioFormat.OGG_OPUS,
    ): File = withContext(Dispatchers.IO) {
        val target = createEphemeralChunkFile(utteranceId, format.extension)
        when (format) {
            VaultAudioFormat.OGG_OPUS -> opusEncoder.encodePcmFloatToOgg(pcm16k, target)
            VaultAudioFormat.WAV_PCM16 -> AudioChunkDecoder.writePcm16kMonoWavBlocking(pcm16k, target)
        }
        target
    }

    /**
     * Called upon transcript commit:
     * - Free users (or Pro with Vault disabled): deletes [stagedCacheFile] from `cacheDir` immediately.
     * - Pro users (`hasFeature(RAW_AUDIO_VAULT)`): atomically moves/encodes into `filesDir/audio_vault/`
     *   and enforces [policy] TTL + GB quota limits.
     */
    suspend fun finalizeUtteranceAudio(
        utteranceId: String,
        pcm16k: FloatArray? = null,
        stagedCacheFile: File? = null,
        vaultEnabledByUser: Boolean = true,
        policy: VaultRetentionPolicy = VaultRetentionPolicy(),
        capturedAtEpochMs: Long = clockEpochMs(),
    ): CommittedUtteranceAudio = withContext(Dispatchers.IO) {
        val canPersistVault = vaultEnabledByUser &&
            entitlementRepository.hasFeature(ProFeature.RAW_AUDIO_VAULT)

        if (!canPersistVault) {
            stagedCacheFile?.let { purgeFileQuietly(it) }
            purgeMatchingEphemeralFiles(utteranceId)
            return@withContext CommittedUtteranceAudio.DeletedEphemeral
        }

        vaultDir.mkdirs()
        val safeId = sanitizeId(utteranceId)
        val targetFormat = policy.preferredFormat
        val destFile = File(vaultDir, "$safeId.${targetFormat.extension}")

        val reusableStaged = stagedCacheFile?.takeIf { candidate ->
            candidate.isFile &&
                candidate.length() > 0L &&
                candidate.extension.equals(targetFormat.extension, ignoreCase = true)
        }

        if (reusableStaged != null) {
            if (destFile.exists()) destFile.delete()
            if (!reusableStaged.renameTo(destFile)) {
                reusableStaged.copyTo(destFile, overwrite = true)
                purgeFileQuietly(reusableStaged)
            }
        } else {
            requireNotNull(pcm16k) {
                "pcm16k is required to persist utterance $utteranceId when stagedCacheFile is absent or different format"
            }
            when (targetFormat) {
                VaultAudioFormat.OGG_OPUS -> opusEncoder.encodePcmFloatToOgg(pcm16k, destFile)
                VaultAudioFormat.WAV_PCM16 -> AudioChunkDecoder.writePcm16kMonoWavBlocking(pcm16k, destFile)
            }
            stagedCacheFile?.let { purgeFileQuietly(it) }
        }

        purgeMatchingEphemeralFiles(utteranceId)
        destFile.setLastModified(capturedAtEpochMs)

        // Enforce TTL & max GB quota immediately so Vault never exceeds configured cap
        pruneVault(policy = policy, protectedFile = destFile)

        CommittedUtteranceAudio.PersistedInVault(
            file = destFile,
            format = targetFormat,
            sizeBytes = destFile.length(),
        )
    }

    /**
     * Sweeps orphaned `cacheDir/ephemeral_audio/` files older than [ephemeralMaxAgeMs]
     * and enforces Pro Vault TTL (`7d`, `30d`, `90d`, `Unlimited`) + byte-quota LRU/FIFO pruning.
     */
    suspend fun pruneVault(
        policy: VaultRetentionPolicy = VaultRetentionPolicy(),
        ephemeralMaxAgeMs: Long = DEFAULT_EPHEMERAL_ORPHAN_MAX_AGE_MS,
        protectedFile: File? = null,
    ): VaultPruneReport = withContext(Dispatchers.IO) {
        val nowMs = clockEpochMs()

        // 1. Sweep orphaned ephemeral cache files
        var deletedOrphans = 0
        if (ephemeralCacheDir.isDirectory) {
            val cutoff = nowMs - ephemeralMaxAgeMs.coerceAtLeast(0L)
            ephemeralCacheDir.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() <= cutoff) {
                    if (file.delete()) deletedOrphans++
                }
            }
        }

        if (!vaultDir.isDirectory) {
            return@withContext VaultPruneReport(
                deletedExpiredCount = 0,
                deletedQuotaCount = 0,
                deletedOrphanCacheCount = deletedOrphans,
                remainingVaultBytes = 0L,
            )
        }

        var vaultFiles = vaultDir.listFiles()
            ?.filter { it.isFile }
            .orEmpty()

        // 2. Prune files past TTL (7d / 30d / 90d; null = Unlimited)
        var deletedExpired = 0
        val ttlDays = policy.ttl.days
        if (ttlDays != null) {
            val ttlCutoffMs = nowMs - ttlDays * MILLIS_PER_DAY
            val survivors = ArrayList<File>(vaultFiles.size)
            for (file in vaultFiles) {
                if (file != protectedFile && file.lastModified() < ttlCutoffMs) {
                    if (file.delete()) {
                        deletedExpired++
                    }
                } else {
                    survivors += file
                }
            }
            vaultFiles = survivors
        }

        // 3. Prune oldest files until total bytes <= policy.maxStorageBytes
        val maxBytes = policy.maxStorageBytes.coerceAtLeast(0L)
        val sortedOldestFirst = vaultFiles.sortedWith(
            compareBy<File> { it.lastModified() }.thenBy { it.name },
        )
        var totalBytes = sortedOldestFirst.sumOf { it.length() }
        var deletedQuota = 0

        if (totalBytes > maxBytes) {
            for (candidate in sortedOldestFirst) {
                if (totalBytes <= maxBytes) break
                if (candidate == protectedFile && candidate.length() <= maxBytes) continue
                val len = candidate.length()
                if (candidate.delete()) {
                    totalBytes = (totalBytes - len).coerceAtLeast(0L)
                    deletedQuota++
                }
            }
        }

        VaultPruneReport(
            deletedExpiredCount = deletedExpired,
            deletedQuotaCount = deletedQuota,
            deletedOrphanCacheCount = deletedOrphans,
            remainingVaultBytes = computeVaultUsageBytesBlocking(),
        )
    }

    fun computeVaultUsageBytesBlocking(): Long {
        if (!vaultDir.isDirectory) return 0L
        return vaultDir.listFiles()
            ?.filter { it.isFile }
            ?.sumOf { it.length() }
            ?: 0L
    }

    private fun purgeMatchingEphemeralFiles(utteranceId: String) {
        if (!ephemeralCacheDir.isDirectory) return
        val prefix = "${sanitizeId(utteranceId)}."
        ephemeralCacheDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(prefix)) {
                purgeFileQuietly(f)
            }
        }
    }

    private fun purgeFileQuietly(file: File) {
        runCatching {
            if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun sanitizeId(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "utterance" }
    }

    companion object {
        const val EPHEMERAL_DIR_NAME = "ephemeral_audio"
        const val VAULT_DIR_NAME = "audio_vault"
        const val MILLIS_PER_DAY = 24L * 60L * 60L * 1_000L
        const val DEFAULT_EPHEMERAL_ORPHAN_MAX_AGE_MS = 60L * 60L * 1_000L // 1 hour
    }
}
