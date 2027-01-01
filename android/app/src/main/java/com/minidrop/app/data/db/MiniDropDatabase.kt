package com.minidrop.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.sqlite.db.SupportSQLiteDatabase
import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

@Entity(tableName = "meta")
data class MetaEntity(@PrimaryKey val key: String, val value: String)

/** direction: in/out；files.state 一列按 direction 区分上传/下载两套词表（与 C# 端一致）。 */
@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["created_at", "id"], orders = [Index.Order.DESC, Index.Order.DESC], name = "idx_messages_timeline"),
        Index(value = ["remote_month", "id"], name = "idx_messages_month"),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "remote_month") val remoteMonth: String,
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "device_name") val deviceName: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
    val text: String?,
    val direction: String,
    @ColumnInfo(name = "received_at") val receivedAt: String,
)

@Entity(
    tableName = "favorites",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class, parentColumns = ["id"], childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class FavoriteEntity(@PrimaryKey @ColumnInfo(name = "message_id") val messageId: String)

@Entity(
    tableName = "files",
    indices = [
        Index(value = ["message_id", "idx"], unique = true, name = "idx_files_message"),
        Index(value = ["version_root"], name = "idx_files_version_root"),
    ],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class, parentColumns = ["id"], childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class FileEntity(
    @PrimaryKey @ColumnInfo(name = "file_id") val fileId: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    val idx: Int,
    val name: String,
    val size: Long,
    val mime: String?,
    @ColumnInfo(name = "sha256") val sha256: String?,
    val direction: String,
    @ColumnInfo(name = "source_path") val sourcePath: String?,
    @ColumnInfo(name = "source_modified_at") val sourceModifiedAt: Long?,
    @ColumnInfo(name = "cache_path") val cachePath: String?,
    val state: String,
    @ColumnInfo(name = "version_root") val versionRoot: String? = null,
    @ColumnInfo(name = "version_number", defaultValue = "1") val versionNumber: Int = 1,
    @ColumnInfo(name = "cache_modified_at") val cacheModifiedAt: Long? = null,
    @ColumnInfo(name = "chunk_size", defaultValue = "0") val chunkSize: Int = 0,
    @ColumnInfo(name = "uploaded_bytes", defaultValue = "0") val uploadedBytes: Long = 0,
)

data class FileVersionRow(
    @androidx.room.Embedded val file: FileEntity,
    val deviceName: String,
    val createdAt: String,
    val note: String?,
    val jobState: String?,
)

@Entity(
    tableName = "upload_jobs",
    indices = [Index(value = ["state", "next_attempt_at", "enqueued_at"], name = "idx_jobs_next")],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class, parentColumns = ["id"], childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class UploadJobEntity(
    @PrimaryKey @ColumnInfo(name = "message_id") val messageId: String,
    val state: String,
    val attempts: Int,
    @ColumnInfo(name = "next_attempt_at") val nextAttemptAt: Long?,
    @ColumnInfo(name = "bytes_done") val bytesDone: Long,
    @ColumnInfo(name = "bytes_total") val bytesTotal: Long,
    @ColumnInfo(name = "error_code") val errorCode: String?,
    @ColumnInfo(name = "error_message") val errorMessage: String?,
    @ColumnInfo(name = "enqueued_at") val enqueuedAt: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
)

@Entity(tableName = "rejected_items")
data class RejectedItemEntity(
    @PrimaryKey @ColumnInfo(name = "remote_path") val remotePath: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "remote_signature") val remoteSignature: String,
    @ColumnInfo(name = "reason_code") val reasonCode: String,
    @ColumnInfo(name = "fail_count") val failCount: Int,
    val quarantined: Int,
    @ColumnInfo(name = "last_failed_at") val lastFailedAt: String,
)

@Entity(tableName = "sync_months")
data class SyncMonthEntity(
    @PrimaryKey val month: String,
    @ColumnInfo(name = "last_scanned_at") val lastScannedAt: String?,
    @ColumnInfo(name = "last_item_signature") val lastItemSignature: String?,
    @ColumnInfo(name = "last_tombstone_signature") val lastTombstoneSignature: String?,
)

data class TimelineRow(
    val id: String,
    val remoteMonth: String,
    val deviceId: String,
    val deviceName: String,
    val createdAt: String,
    val text: String?,
    val direction: String,
    val receivedAt: String,
    val jobState: String?,
    val jobAttempts: Int?,
    val jobNextAttemptAt: Long?,
    val jobBytesDone: Long?,
    val jobBytesTotal: Long?,
    val jobErrorCode: String?,
    val jobErrorMessage: String?,
    val favorite: Boolean,
    @Relation(parentColumn = "id", entityColumn = "message_id") val files: List<FileEntity>,
    val foldedIds: String? = null,
)

@Dao
interface MetaDao {
    @Query("SELECT value FROM meta WHERE key = :key")
    suspend fun get(key: String): String?

    @Query("SELECT value FROM meta WHERE key = :key")
    fun getBlocking(key: String): String?

    @Query("SELECT EXISTS(SELECT 1 FROM meta WHERE key = :key AND value = '1')")
    fun flagFlow(key: String): kotlinx.coroutines.flow.Flow<Boolean>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: MetaEntity)

    @Query("DELETE FROM meta")
    suspend fun clear()
}

@Dao
interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun upsert(entity: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun upsertBlocking(entity: MessageEntity)

    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getById(id: String): MessageEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id = :id)")
    suspend fun exists(id: String): Boolean

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: String)

    @Query("DELETE FROM messages")
    suspend fun deleteAll()

    @Query("SELECT * FROM messages ORDER BY created_at DESC, id DESC LIMIT :limit OFFSET :offset")
    suspend fun timelinePage(limit: Int, offset: Int): List<MessageEntity>

    @Query("SELECT COUNT(*) FROM messages")
    suspend fun count(): Long

    @Query("SELECT COUNT(*) FROM messages WHERE created_at > :time OR (created_at = :time AND id > :id)")
    suspend fun timelinePosition(time: String, id: String): Int

    @Query("SELECT remote_month FROM (SELECT remote_month FROM messages ORDER BY created_at DESC, id DESC LIMIT :limit) GROUP BY remote_month ORDER BY remote_month DESC")
    suspend fun monthsOfNewest(limit: Int): List<String>

    @Query("SELECT id FROM messages WHERE remote_month = :month")
    suspend fun idsByMonth(month: String): List<String>

    @Query("SELECT id FROM messages WHERE remote_month <= :cutoffMonth ORDER BY id")
    suspend fun idsInMonthsUpTo(cutoffMonth: String): List<String>

    @Query("INSERT OR IGNORE INTO favorites(message_id) SELECT id FROM messages WHERE id = :id")
    suspend fun addFavorite(id: String)

    @Query("DELETE FROM favorites WHERE message_id = :id")
    suspend fun removeFavorite(id: String)

    // 按已发布的最高版本折叠，排序与版本历史一致。混合投递只隐藏其中的旧版。
    @Transaction
    @Query(
        """WITH latest AS (
               SELECT r.version_root AS root, (
                   SELECT v.file_id FROM files v
                   WHERE v.version_root = r.version_root
                     AND NOT EXISTS (SELECT 1 FROM upload_jobs q WHERE q.message_id = v.message_id)
                   ORDER BY v.version_number DESC, v.message_id DESC, v.file_id DESC LIMIT 1
               ) AS newest
               FROM files r WHERE r.version_root IS NOT NULL AND :query = '' AND :filter NOT IN ('FAVORITES', 'PENDING')
               GROUP BY r.version_root
           ), folded AS (
               SELECT f.message_id, group_concat(f.file_id) AS ids, count(*) AS n
               FROM latest JOIN files f ON f.file_id = latest.root OR f.version_root = latest.root
               WHERE f.file_id <> latest.newest
               GROUP BY f.message_id
           )
           SELECT m.id AS id, m.remote_month AS remoteMonth, m.device_id AS deviceId,
           m.device_name AS deviceName, m.created_at AS createdAt, m.text AS text,
           m.direction AS direction, m.received_at AS receivedAt,
           j.state AS jobState, j.attempts AS jobAttempts, j.next_attempt_at AS jobNextAttemptAt,
           j.bytes_done AS jobBytesDone, j.bytes_total AS jobBytesTotal,
           j.error_code AS jobErrorCode, j.error_message AS jobErrorMessage, fav.message_id IS NOT NULL AS favorite,
           h.ids AS foldedIds
           FROM messages m LEFT JOIN upload_jobs j ON j.message_id = m.id
           LEFT JOIN favorites fav ON fav.message_id = m.id
           LEFT JOIN folded h ON h.message_id = m.id AND j.message_id IS NULL AND m.id <> :contextId
           WHERE (h.ids IS NULL OR h.n < (SELECT count(*) FROM files WHERE message_id = m.id))
           AND (:query = '' OR instr(lower(m.text), lower(:query))
             OR instr(lower(m.device_name), lower(:query))
             OR EXISTS (SELECT 1 FROM files WHERE message_id = m.id AND instr(lower(name), lower(:query))))
           AND (:filter = 'ALL'
             OR (:filter = 'TEXT' AND length(trim(m.text)) > 0)
             OR (:filter = 'FILES' AND EXISTS (SELECT 1 FROM files WHERE message_id = m.id))
             OR (:filter = 'IMAGES' AND EXISTS (SELECT 1 FROM files WHERE message_id = m.id AND
                (h.ids IS NULL OR instr(',' || h.ids || ',', ',' || file_id || ',') = 0) AND
                (mime LIKE 'image/%' OR lower(name) GLOB '*.png' OR lower(name) GLOB '*.jpg' OR lower(name) GLOB '*.jpeg'
                 OR lower(name) GLOB '*.gif' OR lower(name) GLOB '*.webp' OR lower(name) GLOB '*.bmp'
                 OR lower(name) GLOB '*.heic' OR lower(name) GLOB '*.heif')))
             OR (:filter = 'PENDING' AND j.message_id IS NOT NULL)
             OR (:filter = 'FAVORITES' AND fav.message_id IS NOT NULL))
           ORDER BY m.created_at DESC, m.id DESC LIMIT :limit""",
    )
    fun timelineRows(limit: Int, filter: String, query: String, contextId: String): Flow<List<TimelineRow>>

    fun timelineFlow(limit: Int, filter: String = "ALL", query: String = "", contextId: String = "") =
        timelineRows(limit, filter, query, contextId).map { rows ->
            rows.map { row ->
                val hidden = row.foldedIds?.split(',')?.toSet()
                if (hidden == null) row else row.copy(files = row.files.filterNot { it.fileId in hidden })
            }
        }
}

private const val FILE_VERSIONS = """
    SELECT f.*, m.device_name AS deviceName, m.created_at AS createdAt, m.text AS note, j.state AS jobState
    FROM files src JOIN files f ON f.file_id = COALESCE(src.version_root, src.file_id)
                               OR f.version_root = COALESCE(src.version_root, src.file_id)
    JOIN messages m ON m.id = f.message_id
    LEFT JOIN upload_jobs j ON j.message_id = m.id
    WHERE src.file_id = :fileId
    ORDER BY f.version_number DESC, f.message_id DESC, f.file_id DESC
"""

@Dao
interface FileDao {
    @Query(FILE_VERSIONS)
    suspend fun versions(fileId: String): List<FileVersionRow>

    @Query(FILE_VERSIONS)
    fun observeVersions(fileId: String): kotlinx.coroutines.flow.Flow<List<FileVersionRow>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: FileEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertBlocking(entity: FileEntity)

    @Query("SELECT * FROM files WHERE file_id = :fileId")
    suspend fun getById(fileId: String): FileEntity?

    @Query("SELECT * FROM files WHERE message_id = :messageId ORDER BY idx")
    suspend fun getByMessage(messageId: String): List<FileEntity>

    @Query("UPDATE files SET state = :state WHERE file_id = :fileId")
    suspend fun setState(fileId: String, state: String)

    @Query("UPDATE files SET uploaded_bytes = :bytes WHERE file_id = :fileId")
    suspend fun saveCheckpoint(fileId: String, bytes: Long)

    @Query("UPDATE files SET state = 'uploaded', sha256 = :sha256, uploaded_bytes = size WHERE file_id = :fileId")
    suspend fun setUploaded(fileId: String, sha256: String)

    @Query("UPDATE files SET cache_path = :path, cache_modified_at = :modified, state = :state WHERE file_id = :fileId")
    suspend fun setCachePath(fileId: String, path: String, state: String, modified: Long? = null)

    @Query("UPDATE files SET state = :to WHERE message_id = :messageId AND state = :from")
    suspend fun setStateBulk(messageId: String, from: String, to: String)

    @Query("UPDATE files SET state = :to WHERE state = 'uploading'")
    suspend fun setStateBulkAllUploading(to: String)

    @Query("UPDATE files SET state = 'remote' WHERE state = 'downloading'")
    suspend fun recoverDownloads()

    @Query("SELECT EXISTS(SELECT 1 FROM files WHERE state = 'downloading')")
    suspend fun hasActiveDownloads(): Boolean

    @Query("SELECT source_path FROM files WHERE source_path IS NOT NULL")
    suspend fun referencedSourcePaths(): List<String>
}

@Dao
interface JobDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: UploadJobEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertBlocking(entity: UploadJobEntity)

    @Query("SELECT * FROM upload_jobs WHERE message_id = :messageId")
    suspend fun getById(messageId: String): UploadJobEntity?

    @Query("SELECT * FROM upload_jobs WHERE message_id = :messageId")
    fun getByIdBlocking(messageId: String): UploadJobEntity?

    /** 原子 claim：事务中选取最早 queued 或到期 retry_wait 并置 uploading。 */
    @Transaction
    suspend fun claimNext(nowMs: Long): UploadJobEntity? {
        val candidate = selectNext(nowMs) ?: return null
        val updated = updateToUploading(candidate.messageId, nowMs)
        return if (updated > 0) getById(candidate.messageId) else null
    }

    @Query(
        """SELECT * FROM upload_jobs
           WHERE state = 'queued' OR (state = 'retry_wait' AND next_attempt_at <= :nowMs)
           ORDER BY enqueued_at LIMIT 1""",
    )
    suspend fun selectNext(nowMs: Long): UploadJobEntity?

    @Query(
        """UPDATE upload_jobs SET state = 'uploading', error_code = NULL, error_message = NULL,
           updated_at = :nowMs WHERE message_id = :messageId AND state IN ('queued','retry_wait')""",
    )
    suspend fun updateToUploading(messageId: String, nowMs: Long): Int

    @Query(
        """UPDATE upload_jobs SET state = :state, attempts = :attempts, next_attempt_at = :nextAttemptAt,
           error_code = :errorCode, error_message = :errorMessage, updated_at = :now WHERE message_id = :messageId""",
    )
    suspend fun setState(
        messageId: String,
        state: String,
        attempts: Int,
        nextAttemptAt: Long?,
        errorCode: String?,
        errorMessage: String?,
        now: String,
    )

    @Query("UPDATE upload_jobs SET bytes_done = :bytesDone, updated_at = :now WHERE message_id = :messageId")
    suspend fun setProgress(messageId: String, bytesDone: Long, now: String)

    @Query("UPDATE upload_jobs SET bytes_done = :bytesDone WHERE message_id = :messageId AND state = 'uploading'")
    fun setInFlightProgress(messageId: String, bytesDone: Long)

    @Query("DELETE FROM upload_jobs WHERE message_id = :messageId")
    suspend fun delete(messageId: String)

    @Query("SELECT EXISTS(SELECT 1 FROM upload_jobs WHERE state = 'failed')")
    fun hasFailures(): kotlinx.coroutines.flow.Flow<Boolean>

    @Query("SELECT COUNT(*) FROM upload_jobs WHERE state = :state")
    suspend fun count(state: String): Long

    @Query(
        """UPDATE upload_jobs SET state = 'queued', attempts = 0, next_attempt_at = NULL,
           error_code = NULL, error_message = NULL, updated_at = :now
           WHERE state = 'failed' AND error_code = 'AUTH'""",
    )
    suspend fun requeueAuthFailed(now: String): Int

    @Query(
        """UPDATE upload_jobs SET state = 'queued', attempts = 0, next_attempt_at = NULL,
           error_code = NULL, error_message = NULL, updated_at = :now
           WHERE message_id = :messageId AND state IN ('failed','retry_wait','uploading')""",
    )
    suspend fun requeue(messageId: String, now: String): Int

    @Query(
        """UPDATE upload_jobs SET state = 'queued', attempts = 0, next_attempt_at = NULL,
           error_code = NULL, error_message = NULL, updated_at = :now
           WHERE message_id = :messageId AND state IN ('failed','retry_wait')""",
    )
    suspend fun retryFromTimeline(messageId: String, now: String): Int

    @Query("UPDATE upload_jobs SET state = 'queued', updated_at = :now WHERE state = 'uploading'")
    suspend fun recoverUploading(now: String): Int

    @Query("SELECT MIN(next_attempt_at) FROM upload_jobs WHERE state = 'retry_wait' AND next_attempt_at > :nowMs")
    suspend fun nextRetryWaitAt(nowMs: Long): Long?
}

@Dao
interface RejectedDao {
    @Query("SELECT * FROM rejected_items WHERE remote_path = :path")
    suspend fun getByPath(path: String): RejectedItemEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: RejectedItemEntity)

    @Query("DELETE FROM rejected_items WHERE remote_path = :path")
    suspend fun remove(path: String)

    @Query("UPDATE rejected_items SET quarantined = 0, fail_count = 0")
    suspend fun clearQuarantine()

    /** 记录一次拒绝；同签名累加，第 3 次标记 quarantine；签名变化清零重试。 */
    @Transaction
    suspend fun recordFailure(
        remotePath: String,
        messageId: String,
        signature: String,
        reasonCode: String,
        now: String,
    ) {
        val prev = getByPath(remotePath)
        if (prev != null && prev.remoteSignature != signature) {
            remove(remotePath)
        }
        val count = if (prev != null && prev.remoteSignature == signature) prev.failCount + 1 else 1
        upsert(
            RejectedItemEntity(
                remotePath, messageId, signature, reasonCode, count,
                if (count >= 3) 1 else 0, now,
            ),
        )
    }

    /** quarantined 且签名未变 → true；签名变化 → 清除记录并重新尝试。 */
    @Transaction
    suspend fun shouldSkip(remotePath: String, signature: String): Boolean {
        val row = getByPath(remotePath) ?: return false
        if (row.quarantined != 1) return false
        if (row.remoteSignature == signature) return true
        remove(remotePath)
        return false
    }
}

@Dao
interface SyncMonthDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncMonthEntity)
}

@Database(
    entities = [
        MetaEntity::class, MessageEntity::class, FileEntity::class, FavoriteEntity::class,
        UploadJobEntity::class, RejectedItemEntity::class, SyncMonthEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class MiniDropDatabase : RoomDatabase() {
    abstract fun metaDao(): MetaDao
    abstract fun messageDao(): MessageDao
    abstract fun fileDao(): FileDao
    abstract fun jobDao(): JobDao
    abstract fun rejectedDao(): RejectedDao
    abstract fun syncMonthDao(): SyncMonthDao

    companion object {
        val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS favorites (
                    message_id TEXT NOT NULL PRIMARY KEY,
                    FOREIGN KEY(message_id) REFERENCES messages(id) ON DELETE CASCADE)""")
            }
        }

        val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE files ADD COLUMN version_root TEXT")
                db.execSQL("ALTER TABLE files ADD COLUMN cache_modified_at INTEGER")
                db.execSQL("ALTER TABLE files ADD COLUMN version_number INTEGER NOT NULL DEFAULT 1")
                db.execSQL("CREATE INDEX idx_files_version_root ON files(version_root)")
            }
        }

        val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE files ADD COLUMN chunk_size INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE files ADD COLUMN uploaded_bytes INTEGER NOT NULL DEFAULT 0")
                db.execSQL("DELETE FROM rejected_items WHERE reason_code = 'SCHEMA_VERSION'")
            }
        }

        fun build(context: Context): MiniDropDatabase {
            val db = Room.databaseBuilder(context, MiniDropDatabase::class.java, "minidrop.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .addCallback(object : androidx.room.RoomDatabase.Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        // 与设计文档 §4.1 一致的外键（Room 不生成 CHECK/外键时在此补齐）
                        db.execSQL("PRAGMA foreign_keys = ON")
                    }

                    override fun onOpen(db: SupportSQLiteDatabase) {
                        db.execSQL("PRAGMA foreign_keys = ON")
                    }
                })
                .build()
            return db
        }
    }
}

fun nowUtcString(): String =
    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.ROOT)
        .withZone(java.time.ZoneOffset.UTC)
        .format(java.time.Instant.now())
