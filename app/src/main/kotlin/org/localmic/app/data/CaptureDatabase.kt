package org.localmic.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import java.util.Locale
import java.util.WeakHashMap
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "transcripts",
    indices = [
        Index(value = ["createdAtEpochMs"]),
        Index(value = ["audioVaultPath"]),
    ],
)
data class TranscriptEntity(
    @PrimaryKey val id: String,
    val createdAtEpochMs: Long,
    val durationMs: Long,
    val text: String,
    val cleanText: String,
    val matchedPrefixRuleId: String? = null,
    val captureMode: String,
    val modelId: String,
    val inferenceMs: Long,
    val rtf: Float,
    val audioVaultPath: String? = null,
    val audioFormat: String? = null,
    val audioBytes: Long? = null,
    val routingStatus: String = ROUTING_LOCAL_ONLY,
) {
    companion object {
        const val ROUTING_LOCAL_ONLY = "LOCAL_ONLY"
        const val ROUTING_QUEUED = "QUEUED"
        const val ROUTING_DELIVERED = "DELIVERED"
        const val ROUTING_FAILED = "FAILED"
    }
}

@Fts4(contentEntity = TranscriptEntity::class)
@Entity(tableName = "transcripts_fts")
data class TranscriptFtsEntity(
    val text: String,
    val cleanText: String,
)

@Entity(
    tableName = "pending_chunks",
    indices = [Index(value = ["createdAtEpochMs"])],
)
data class PendingChunkEntity(
    @PrimaryKey val id: String,
    val createdAtEpochMs: Long,
    val oggFilePath: String,
    val durationMs: Long,
    val retryCount: Int = 0,
)

@Entity(
    tableName = "outbox_jobs",
    indices = [
        Index(value = ["nextRetryEpochMs"]),
        Index(value = ["utteranceId"]),
    ],
)
data class OutboxJobEntity(
    @PrimaryKey val jobId: String,
    val utteranceId: String,
    val destinationType: String,
    val payloadJson: String,
    val attemptCount: Int = 0,
    val nextRetryEpochMs: Long = 0L,
    val lastError: String? = null,
)

@Entity(
    tableName = "benchmark_runs",
    indices = [
        Index(value = ["createdAtEpochMs"]),
        Index(value = ["batchId"]),
    ],
)
data class BenchmarkRunEntity(
    @PrimaryKey val id: String,
    val batchId: String,
    val createdAtEpochMs: Long,
    val clipLabel: String,
    val modelId: String,
    val modelName: String,
    val audioDurationSeconds: Float,
    val decodeWallTimeMs: Long,
    val rtf: Float,
    val nativeHeapDeltaMb: Float,
    val transcriptText: String,
)

@Dao
interface TranscriptDao {
    @Query("SELECT * FROM transcripts ORDER BY createdAtEpochMs DESC, id DESC")
    fun observeAll(): Flow<List<TranscriptEntity>>

    @Query("SELECT * FROM transcripts ORDER BY createdAtEpochMs DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<TranscriptEntity>>

    @Query("SELECT * FROM transcripts WHERE audioVaultPath IS NOT NULL ORDER BY createdAtEpochMs DESC, id DESC")
    fun observeVaultItems(): Flow<List<TranscriptEntity>>

    @Query("SELECT * FROM transcripts WHERE audioVaultPath IS NOT NULL")
    suspend fun listVaultLinkedItems(): List<TranscriptEntity>

    @Query("UPDATE transcripts SET audioVaultPath = NULL, audioFormat = NULL, audioBytes = NULL WHERE id = :id")
    suspend fun clearVaultAudioReference(id: String)

    @Query(
        """
        SELECT transcripts.* FROM transcripts
        JOIN transcripts_fts ON transcripts.rowid = transcripts_fts.rowid
        WHERE transcripts_fts MATCH :ftsQuery
        ORDER BY transcripts.createdAtEpochMs DESC, transcripts.id DESC
        """
    )
    fun searchFts(ftsQuery: String): Flow<List<TranscriptEntity>>

    @Query("SELECT * FROM transcripts WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): TranscriptEntity?

    @Upsert
    suspend fun upsert(entity: TranscriptEntity)

    @Query("UPDATE transcripts SET routingStatus = :status WHERE id = :id")
    suspend fun updateRoutingStatus(id: String, status: String)

    @Query("DELETE FROM transcripts WHERE id = :id")
    suspend fun deleteById(id: String)

    companion object {
        private val TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")

        /**
         * Extracts alphanumeric tokens, lowercases them (preventing FTS4 reserved uppercase
         * operators like `AND`, `OR`, `NOT`, `NEAR` from causing syntax errors), and formats
         * prefix query `"token1* token2*"`. Returns `null` if no alphanumeric tokens exist.
         */
        fun sanitizeFtsQuery(rawInput: String): String? {
            val tokens = TOKEN_REGEX.findAll(rawInput)
                .map { it.value.lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
                .toList()
            if (tokens.isEmpty()) return null
            return tokens.joinToString(separator = " ") { "$it*" }
        }
    }
}

@Dao
interface PendingChunkDao {
    @Query("SELECT COUNT(*) FROM pending_chunks")
    fun observeCount(): Flow<Int>

    @Query("SELECT * FROM pending_chunks ORDER BY createdAtEpochMs ASC, id ASC")
    suspend fun listOldestFirst(): List<PendingChunkEntity>

    @Upsert
    suspend fun upsert(entity: PendingChunkEntity)

    @Query("DELETE FROM pending_chunks WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("UPDATE pending_chunks SET retryCount = retryCount + 1 WHERE id = :id")
    suspend fun incrementRetry(id: String)
}

@Dao
interface OutboxJobDao {
    @Query("SELECT COUNT(*) FROM outbox_jobs")
    fun observePendingCount(): Flow<Int>

    @Query("SELECT * FROM outbox_jobs ORDER BY jobId ASC")
    fun observeAllJobs(): Flow<List<OutboxJobEntity>>

    @Query("SELECT * FROM outbox_jobs WHERE nextRetryEpochMs <= :nowEpochMs ORDER BY jobId ASC")
    suspend fun listDueJobs(nowEpochMs: Long): List<OutboxJobEntity>

    @Query("SELECT * FROM outbox_jobs ORDER BY jobId ASC")
    suspend fun listAllChronological(): List<OutboxJobEntity>

    @Query("SELECT COUNT(*) FROM outbox_jobs WHERE utteranceId = :utteranceId")
    suspend fun countForUtterance(utteranceId: String): Int

    @Upsert
    suspend fun upsert(entity: OutboxJobEntity)

    @Query("DELETE FROM outbox_jobs WHERE jobId = :jobId")
    suspend fun deleteById(jobId: String)
}

@Dao
interface BenchmarkRunDao {
    @Query("SELECT * FROM benchmark_runs ORDER BY createdAtEpochMs DESC, id ASC")
    fun observeAllRuns(): Flow<List<BenchmarkRunEntity>>

    @Query("DELETE FROM benchmark_runs")
    suspend fun clearAll()

    @Upsert
    suspend fun insertAll(entries: List<BenchmarkRunEntity>)
}

@Database(
    entities = [
        TranscriptEntity::class,
        TranscriptFtsEntity::class,
        PendingChunkEntity::class,
        OutboxJobEntity::class,
        BenchmarkRunEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class CaptureDatabase : RoomDatabase() {
    abstract fun transcriptDao(): TranscriptDao
    abstract fun pendingChunkDao(): PendingChunkDao
    abstract fun outboxJobDao(): OutboxJobDao
    abstract fun benchmarkRunDao(): BenchmarkRunDao

    companion object {
        const val DATABASE_NAME = "localmic_capture.db"

        private val lock = Any()
        private val instancesByApp = WeakHashMap<Context, CaptureDatabase>()

        fun build(context: Context): CaptureDatabase {
            val appContext = context.applicationContext
            synchronized(lock) {
                instancesByApp[appContext]?.let { existing ->
                    if (existing.isOpen) return existing
                }
                return Room.databaseBuilder(
                    appContext,
                    CaptureDatabase::class.java,
                    DATABASE_NAME,
                ).build().also { created ->
                    instancesByApp[appContext] = created
                }
            }
        }
    }
}
