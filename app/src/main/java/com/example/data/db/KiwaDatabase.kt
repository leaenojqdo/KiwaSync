package com.example.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "saf_folders")
data class SafFolderEntity(
    @PrimaryKey val treeUri: String,
    val displayName: String,
    val remoteName: String,
    val remoteSubPath: String,
    val conflictPolicy: String,
    val deleteAfterVerify: Boolean,
    val verifyWithHash: Boolean,
    val hasPermission: Boolean,
    val totalFreedBytes: Long = 0L,
    val lastScannedAt: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "transfer_tasks")
data class TransferTaskEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val jobGroupId: String,
    val direction: String,
    val sourceUri: String,
    val sourceName: String,
    val relativePath: String,
    val sourceSizeBytes: Long,
    val sourceLastModified: Long,
    val sourceSha256: String? = null,
    val sourceMd5: String? = null,
    val sourceSha1: String? = null,
    val stagedFilePath: String? = null,
    val remoteName: String,
    val remotePath: String,
    val conflictPolicy: String,
    val deleteSourceAfterVerify: Boolean,
    val canSafDelete: Boolean,
    val state: String,
    val bytesTransferred: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val remoteSizeBytes: Long? = null,
    val remoteHashType: String? = null,
    val remoteHashValue: String? = null,
    val verificationMethod: String? = null,
    val verificationPassed: Boolean = false,
    val rcloneJobId: Long? = null,
    val retryCount: Int = 0,
    val maxRetries: Int = 3,
    val errorMessage: String? = null,
    val safFolderTreeUri: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
)

@Entity(tableName = "transfer_history")
data class TransferHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val taskId: Long,
    val sourceName: String,
    val destination: String,
    val direction: String,
    val sizeBytes: Long,
    val finalState: String,
    val verificationMethod: String?,
    val sourceDeleted: Boolean,
    val freedBytes: Long,
    val detailMessage: String?,
    val recordedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "diagnostic_logs")
data class DiagnosticLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val level: String,
    val tag: String,
    val sanitizedMessage: String,
    val timestamp: Long = System.currentTimeMillis(),
)

@Dao
interface SafFolderDao {
    @Query("SELECT * FROM saf_folders ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<SafFolderEntity>>

    @Query("SELECT * FROM saf_folders WHERE treeUri = :uri LIMIT 1")
    suspend fun findByUri(uri: String): SafFolderEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(folder: SafFolderEntity)

    @Query("UPDATE saf_folders SET hasPermission = :hasPerm WHERE treeUri = :uri")
    suspend fun updatePermission(uri: String, hasPerm: Boolean)

    @Query("UPDATE saf_folders SET totalFreedBytes = totalFreedBytes + :bytes WHERE treeUri = :uri")
    suspend fun addFreedBytes(uri: String, bytes: Long)

    @Query("UPDATE saf_folders SET lastScannedAt = :timestamp WHERE treeUri = :uri")
    suspend fun updateLastScanned(uri: String, timestamp: Long)

    @Query("DELETE FROM saf_folders WHERE treeUri = :uri")
    suspend fun deleteByUri(uri: String)
}

@Dao
interface TransferTaskDao {
    @Query("SELECT * FROM transfer_tasks ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<TransferTaskEntity>>

    @Query("SELECT * FROM transfer_tasks WHERE state NOT IN ('COMPLETED', 'FAILED', 'RETAINED') ORDER BY createdAt ASC")
    suspend fun getPendingOrInFlight(): List<TransferTaskEntity>

    @Query("SELECT * FROM transfer_tasks WHERE state IN ('STAGING', 'STAGED', 'UPLOADING', 'DELETE_PENDING')")
    suspend fun getInFlight(): List<TransferTaskEntity>

    @Query("SELECT stagedFilePath FROM transfer_tasks WHERE stagedFilePath IS NOT NULL AND state NOT IN ('COMPLETED', 'FAILED', 'RETAINED')")
    suspend fun getActiveStagedPaths(): List<String>

    @Query("SELECT * FROM transfer_tasks WHERE id = :id LIMIT 1")
    suspend fun findById(id: Long): TransferTaskEntity?

    @Query("SELECT * FROM transfer_tasks WHERE sourceUri = :sourceUri AND remoteName = :remoteName AND remotePath = :remotePath AND state NOT IN ('FAILED', 'RETAINED') LIMIT 1")
    suspend fun findDuplicateActiveOrDone(sourceUri: String, remoteName: String, remotePath: String): TransferTaskEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(task: TransferTaskEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(tasks: List<TransferTaskEntity>): List<Long>

    @Update
    suspend fun update(task: TransferTaskEntity)

    @Query("DELETE FROM transfer_tasks WHERE state IN ('COMPLETED', 'FAILED', 'RETAINED')")
    suspend fun clearFinishedFromQueue()

    @Query("DELETE FROM transfer_tasks WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface TransferHistoryDao {
    @Query("SELECT * FROM transfer_history ORDER BY recordedAt DESC LIMIT 200")
    fun observeRecent(): Flow<List<TransferHistoryEntity>>

    @Query("SELECT COALESCE(SUM(freedBytes), 0) FROM transfer_history")
    fun observeTotalFreedBytes(): Flow<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: TransferHistoryEntity)

    @Query("SELECT COUNT(*) FROM transfer_history")
    suspend fun count(): Int
}

@Dao
interface DiagnosticLogDao {
    @Query("SELECT * FROM diagnostic_logs ORDER BY timestamp DESC LIMIT 200")
    fun observeRecent(): Flow<List<DiagnosticLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: DiagnosticLogEntity)

    @Query("DELETE FROM diagnostic_logs")
    suspend fun clearAll()

    @Query("DELETE FROM diagnostic_logs WHERE id NOT IN (SELECT id FROM diagnostic_logs ORDER BY timestamp DESC LIMIT 500)")
    suspend fun trimOld()
}

@Entity(tableName = "local_servers")
data class LocalServerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val protocol: String,
    val targetMode: String,
    val remoteName: String,
    val remotePath: String,
    val listenAddress: String,
    val port: Int,
    val readOnly: Boolean,
    val authEnabled: Boolean,
    val authUsername: String,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB)
    val authPasswordEnc: ByteArray? = null,
    val vfsCachePreset: String,
    val dlnaUuid: String = "",
    val dlnaFriendlyName: String = "",
    val dlnaInterfaceName: String = "",
    val dlnaAnnounceIntervalSec: Int = 300,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LocalServerEntity) return false
        return id == other.id &&
            name == other.name &&
            protocol == other.protocol &&
            targetMode == other.targetMode &&
            remoteName == other.remoteName &&
            remotePath == other.remotePath &&
            listenAddress == other.listenAddress &&
            port == other.port &&
            readOnly == other.readOnly &&
            authEnabled == other.authEnabled &&
            authUsername == other.authUsername &&
            (authPasswordEnc?.contentEquals(other.authPasswordEnc) ?: (other.authPasswordEnc == null)) &&
            vfsCachePreset == other.vfsCachePreset &&
            dlnaUuid == other.dlnaUuid &&
            dlnaFriendlyName == other.dlnaFriendlyName &&
            dlnaInterfaceName == other.dlnaInterfaceName &&
            dlnaAnnounceIntervalSec == other.dlnaAnnounceIntervalSec &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + protocol.hashCode()
        result = 31 * result + targetMode.hashCode()
        result = 31 * result + remoteName.hashCode()
        result = 31 * result + remotePath.hashCode()
        result = 31 * result + listenAddress.hashCode()
        result = 31 * result + port
        result = 31 * result + readOnly.hashCode()
        result = 31 * result + authEnabled.hashCode()
        result = 31 * result + authUsername.hashCode()
        result = 31 * result + (authPasswordEnc?.contentHashCode() ?: 0)
        result = 31 * result + vfsCachePreset.hashCode()
        result = 31 * result + dlnaUuid.hashCode()
        result = 31 * result + dlnaFriendlyName.hashCode()
        result = 31 * result + dlnaInterfaceName.hashCode()
        result = 31 * result + dlnaAnnounceIntervalSec
        result = 31 * result + createdAt.hashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}

@Entity(
    tableName = "server_sources",
    foreignKeys = [
        ForeignKey(
            entity = LocalServerEntity::class,
            parentColumns = ["id"],
            childColumns = ["serverId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["serverId"])],
)
data class ServerSourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val serverId: Long,
    val mountName: String,
    val remoteName: String,
    val remotePath: String,
    val sortOrder: Int = 0,
)

data class LocalServerWithSources(
    @Embedded val server: LocalServerEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "serverId",
    )
    val sources: List<ServerSourceEntity>,
)

@Dao
interface LocalServerDao {
    @Transaction
    @Query("SELECT * FROM local_servers ORDER BY createdAt ASC")
    fun observeAllWithSources(): Flow<List<LocalServerWithSources>>

    @Transaction
    @Query("SELECT * FROM local_servers ORDER BY createdAt ASC")
    suspend fun getAllWithSources(): List<LocalServerWithSources>

    @Transaction
    @Query("SELECT * FROM local_servers WHERE id = :id LIMIT 1")
    suspend fun findWithSourcesById(id: Long): LocalServerWithSources?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertServer(server: LocalServerEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSources(sources: List<ServerSourceEntity>)

    @Query("DELETE FROM server_sources WHERE serverId = :serverId")
    suspend fun deleteSourcesForServer(serverId: Long)

    @Query("DELETE FROM local_servers WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Transaction
    suspend fun saveWithSources(
        server: LocalServerEntity,
        sources: List<ServerSourceEntity>,
    ): Long {
        val savedId = upsertServer(server)
        deleteSourcesForServer(savedId)
        if (sources.isNotEmpty()) {
            insertSources(
                sources.mapIndexed { index, src ->
                    src.copy(id = 0, serverId = savedId, sortOrder = index)
                },
            )
        }
        return savedId
    }
}

@Database(
    entities = [
        SafFolderEntity::class,
        TransferTaskEntity::class,
        TransferHistoryEntity::class,
        DiagnosticLogEntity::class,
        LocalServerEntity::class,
        ServerSourceEntity::class,
    ],
    version = 3,
    exportSchema = false,
)
abstract class KiwaDatabase : RoomDatabase() {
    abstract fun safFolderDao(): SafFolderDao
    abstract fun transferTaskDao(): TransferTaskDao
    abstract fun transferHistoryDao(): TransferHistoryDao
    abstract fun diagnosticLogDao(): DiagnosticLogDao
    abstract fun localServerDao(): LocalServerDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `local_servers` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `protocol` TEXT NOT NULL,
                        `targetMode` TEXT NOT NULL,
                        `remoteName` TEXT NOT NULL,
                        `remotePath` TEXT NOT NULL,
                        `listenAddress` TEXT NOT NULL,
                        `port` INTEGER NOT NULL,
                        `readOnly` INTEGER NOT NULL,
                        `authEnabled` INTEGER NOT NULL,
                        `authUsername` TEXT NOT NULL,
                        `authPasswordEnc` BLOB,
                        `vfsCachePreset` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `server_sources` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `serverId` INTEGER NOT NULL,
                        `mountName` TEXT NOT NULL,
                        `remoteName` TEXT NOT NULL,
                        `remotePath` TEXT NOT NULL,
                        `sortOrder` INTEGER NOT NULL,
                        FOREIGN KEY(`serverId`) REFERENCES `local_servers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_server_sources_serverId` ON `server_sources` (`serverId`)",
                )
            }
        }

        val MIGRATION_2_3: Migration = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `local_servers` ADD COLUMN `dlnaUuid` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `local_servers` ADD COLUMN `dlnaFriendlyName` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `local_servers` ADD COLUMN `dlnaInterfaceName` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `local_servers` ADD COLUMN `dlnaAnnounceIntervalSec` INTEGER NOT NULL DEFAULT 300")
            }
        }
    }
}
