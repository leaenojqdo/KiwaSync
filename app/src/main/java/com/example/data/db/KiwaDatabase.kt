package com.example.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update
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

@Database(
    entities = [
        SafFolderEntity::class,
        TransferTaskEntity::class,
        TransferHistoryEntity::class,
        DiagnosticLogEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class KiwaDatabase : RoomDatabase() {
    abstract fun safFolderDao(): SafFolderDao
    abstract fun transferTaskDao(): TransferTaskDao
    abstract fun transferHistoryDao(): TransferHistoryDao
    abstract fun diagnosticLogDao(): DiagnosticLogDao
}
