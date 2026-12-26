package com.example.data.db

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KiwaDatabaseTest {

    private lateinit var db: KiwaDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, KiwaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun queueRecoveryAndImmutableHistory_workTogether() = runTest {
        val taskDao = db.transferTaskDao()
        val historyDao = db.transferHistoryDao()
        val folderDao = db.safFolderDao()

        folderDao.upsert(
            SafFolderEntity(
                treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
                displayName = "DCIM",
                remoteName = "cloud",
                remoteSubPath = "backup/dcim",
                conflictPolicy = "rename",
                deleteAfterVerify = true,
                verifyWithHash = true,
                hasPermission = true,
            ),
        )

        val activeId = taskDao.insert(
            TransferTaskEntity(
                jobGroupId = "grp-1",
                direction = "LOCAL_TO_REMOTE",
                sourceUri = "content://doc/1",
                sourceName = "foto1.jpg",
                relativePath = "foto1.jpg",
                sourceSizeBytes = 2048L,
                sourceLastModified = 100L,
                stagedFilePath = "/tmp/active.tmp",
                remoteName = "cloud",
                remotePath = "backup/dcim/foto1.jpg",
                conflictPolicy = "rename",
                deleteSourceAfterVerify = true,
                canSafDelete = true,
                state = "UPLOADING",
            ),
        )
        val completedId = taskDao.insert(
            TransferTaskEntity(
                jobGroupId = "grp-1",
                direction = "LOCAL_TO_REMOTE",
                sourceUri = "content://doc/2",
                sourceName = "foto2.jpg",
                relativePath = "foto2.jpg",
                sourceSizeBytes = 4096L,
                sourceLastModified = 200L,
                stagedFilePath = "/tmp/done.tmp",
                remoteName = "cloud",
                remotePath = "backup/dcim/foto2.jpg",
                conflictPolicy = "skip",
                deleteSourceAfterVerify = true,
                canSafDelete = true,
                state = "COMPLETED",
            ),
        )

        assertEquals(1, taskDao.getInFlight().size)
        assertEquals(activeId, taskDao.getInFlight().first().id)
        assertEquals(listOf("/tmp/active.tmp"), taskDao.getActiveStagedPaths())

        historyDao.insert(
            TransferHistoryEntity(
                taskId = completedId,
                sourceName = "foto2.jpg",
                destination = "cloud:backup/dcim/foto2.jpg",
                direction = "LOCAL_TO_REMOTE",
                sizeBytes = 4096L,
                finalState = "COMPLETED",
                verificationMethod = "SIZE+HASH_SHA256",
                sourceDeleted = true,
                freedBytes = 4096L,
                detailMessage = "Verificado y liberado",
            ),
        )
        folderDao.addFreedBytes(
            "content://com.android.externalstorage.documents/tree/primary%3ADCIM",
            4096L,
        )

        taskDao.clearFinishedFromQueue()
        val remaining = taskDao.observeAll().first()
        assertEquals(1, remaining.size)
        assertEquals(activeId, remaining.first().id)

        // History and folder freedBytes remain intact after clearing finished queue rows
        assertEquals(1, historyDao.count())
        assertEquals(4096L, historyDao.observeTotalFreedBytes().first())
        val folder = folderDao.findByUri("content://com.android.externalstorage.documents/tree/primary%3ADCIM")
        assertTrue(folder != null && folder.totalFreedBytes == 4096L)
    }

    @Test
    fun localServerDao_savesSourcesAndCascadesDelete() = runTest {
        val dao = db.localServerDao()
        val serverId = dao.saveWithSources(
            server = LocalServerEntity(
                name = "Media",
                protocol = "webdav",
                targetMode = "combine",
                remoteName = "",
                remotePath = "",
                listenAddress = "127.0.0.1",
                port = 8080,
                readOnly = true,
                authEnabled = false,
                authUsername = "",
                authPasswordEnc = null,
                vfsCachePreset = "off",
            ),
            sources = listOf(
                ServerSourceEntity(serverId = 0, mountName = "Cine", remoteName = "gdrive", remotePath = "Movies", sortOrder = 0),
                ServerSourceEntity(serverId = 0, mountName = "Series", remoteName = "s3", remotePath = "TV", sortOrder = 1),
            ),
        )
        val loaded = dao.findWithSourcesById(serverId)!!
        assertEquals(2, loaded.sources.size)
        assertEquals("Cine", loaded.sources.sortedBy { it.sortOrder }.first().mountName)

        dao.deleteById(serverId)
        assertEquals(emptyList<LocalServerWithSources>(), dao.getAllWithSources())
    }

    @Test
    fun migration1To2_preservesExistingDataAndCreatesServerTables() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_kiwa.db"
        context.deleteDatabase(dbName)
        val rawDb = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `saf_folders` (
                `treeUri` TEXT NOT NULL PRIMARY KEY,
                `displayName` TEXT NOT NULL,
                `remoteName` TEXT NOT NULL,
                `remoteSubPath` TEXT NOT NULL,
                `conflictPolicy` TEXT NOT NULL,
                `deleteAfterVerify` INTEGER NOT NULL,
                `verifyWithHash` INTEGER NOT NULL,
                `hasPermission` INTEGER NOT NULL,
                `totalFreedBytes` INTEGER NOT NULL,
                `lastScannedAt` INTEGER NOT NULL,
                `createdAt` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `transfer_tasks` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `jobGroupId` TEXT NOT NULL, `direction` TEXT NOT NULL, `sourceUri` TEXT NOT NULL,
                `sourceName` TEXT NOT NULL, `relativePath` TEXT NOT NULL, `sourceSizeBytes` INTEGER NOT NULL,
                `sourceLastModified` INTEGER NOT NULL, `sourceSha256` TEXT, `sourceMd5` TEXT,
                `sourceSha1` TEXT, `stagedFilePath` TEXT, `remoteName` TEXT NOT NULL, `remotePath` TEXT NOT NULL,
                `conflictPolicy` TEXT NOT NULL, `deleteSourceAfterVerify` INTEGER NOT NULL, `canSafDelete` INTEGER NOT NULL,
                `state` TEXT NOT NULL, `bytesTransferred` INTEGER NOT NULL, `speedBytesPerSec` REAL NOT NULL,
                `remoteSizeBytes` INTEGER, `remoteHashType` TEXT, `remoteHashValue` TEXT,
                `verificationMethod` TEXT, `verificationPassed` INTEGER NOT NULL, `rcloneJobId` INTEGER,
                `retryCount` INTEGER NOT NULL, `maxRetries` INTEGER NOT NULL, `errorMessage` TEXT,
                `safFolderTreeUri` TEXT, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `completedAt` INTEGER
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `transfer_history` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `taskId` INTEGER NOT NULL, `sourceName` TEXT NOT NULL, `destination` TEXT NOT NULL,
                `direction` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL, `finalState` TEXT NOT NULL,
                `verificationMethod` TEXT, `sourceDeleted` INTEGER NOT NULL, `freedBytes` INTEGER NOT NULL,
                `detailMessage` TEXT, `recordedAt` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `diagnostic_logs` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `level` TEXT NOT NULL, `tag` TEXT NOT NULL, `sanitizedMessage` TEXT NOT NULL, `timestamp` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            "INSERT INTO saf_folders VALUES ('content://keep', 'DCIM', 'gdrive', '', 'rename', 0, 1, 1, 1024, 0, 0)",
        )
        rawDb.version = 1
        rawDb.close()

        val migrated = Room.databaseBuilder(context, KiwaDatabase::class.java, dbName)
            .addMigrations(KiwaDatabase.MIGRATION_1_2, KiwaDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        try {
            val existingFolder = kotlinx.coroutines.runBlocking { migrated.safFolderDao().findByUri("content://keep") }
            assertEquals("DCIM", existingFolder?.displayName)
            assertEquals(1024L, existingFolder?.totalFreedBytes)
            assertEquals(0, kotlinx.coroutines.runBlocking { migrated.localServerDao().getAllWithSources().size })
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migration2To3_preservesExistingServersAndAddsDlnaColumns() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_kiwa_v2_v3.db"
        context.deleteDatabase(dbName)
        val rawDb = context.openOrCreateDatabase(dbName, Context.MODE_PRIVATE, null)
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `saf_folders` (
                `treeUri` TEXT NOT NULL PRIMARY KEY, `displayName` TEXT NOT NULL, `remoteName` TEXT NOT NULL,
                `remoteSubPath` TEXT NOT NULL, `conflictPolicy` TEXT NOT NULL, `deleteAfterVerify` INTEGER NOT NULL,
                `verifyWithHash` INTEGER NOT NULL, `hasPermission` INTEGER NOT NULL, `totalFreedBytes` INTEGER NOT NULL,
                `lastScannedAt` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `transfer_tasks` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `jobGroupId` TEXT NOT NULL, `direction` TEXT NOT NULL,
                `sourceUri` TEXT NOT NULL, `sourceName` TEXT NOT NULL, `relativePath` TEXT NOT NULL,
                `sourceSizeBytes` INTEGER NOT NULL, `sourceLastModified` INTEGER NOT NULL, `sourceSha256` TEXT,
                `sourceMd5` TEXT, `sourceSha1` TEXT, `stagedFilePath` TEXT, `remoteName` TEXT NOT NULL,
                `remotePath` TEXT NOT NULL, `conflictPolicy` TEXT NOT NULL, `deleteSourceAfterVerify` INTEGER NOT NULL,
                `canSafDelete` INTEGER NOT NULL, `state` TEXT NOT NULL, `bytesTransferred` INTEGER NOT NULL,
                `speedBytesPerSec` REAL NOT NULL, `remoteSizeBytes` INTEGER, `remoteHashType` TEXT,
                `remoteHashValue` TEXT, `verificationMethod` TEXT, `verificationPassed` INTEGER NOT NULL,
                `rcloneJobId` INTEGER, `retryCount` INTEGER NOT NULL, `maxRetries` INTEGER NOT NULL,
                `errorMessage` TEXT, `safFolderTreeUri` TEXT, `createdAt` INTEGER NOT NULL,
                `updatedAt` INTEGER NOT NULL, `completedAt` INTEGER
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `transfer_history` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `taskId` INTEGER NOT NULL, `sourceName` TEXT NOT NULL,
                `destination` TEXT NOT NULL, `direction` TEXT NOT NULL, `sizeBytes` INTEGER NOT NULL,
                `finalState` TEXT NOT NULL, `verificationMethod` TEXT, `sourceDeleted` INTEGER NOT NULL,
                `freedBytes` INTEGER NOT NULL, `detailMessage` TEXT, `recordedAt` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `diagnostic_logs` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `level` TEXT NOT NULL, `tag` TEXT NOT NULL,
                `sanitizedMessage` TEXT NOT NULL, `timestamp` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `local_servers` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `protocol` TEXT NOT NULL,
                `targetMode` TEXT NOT NULL, `remoteName` TEXT NOT NULL, `remotePath` TEXT NOT NULL,
                `listenAddress` TEXT NOT NULL, `port` INTEGER NOT NULL, `readOnly` INTEGER NOT NULL,
                `authEnabled` INTEGER NOT NULL, `authUsername` TEXT NOT NULL, `authPasswordEnc` BLOB,
                `vfsCachePreset` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        rawDb.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `server_sources` (
                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `serverId` INTEGER NOT NULL,
                `mountName` TEXT NOT NULL, `remoteName` TEXT NOT NULL, `remotePath` TEXT NOT NULL, `sortOrder` INTEGER NOT NULL,
                FOREIGN KEY(`serverId`) REFERENCES `local_servers`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        rawDb.execSQL("CREATE INDEX IF NOT EXISTS `index_server_sources_serverId` ON `server_sources` (`serverId`)")
        rawDb.execSQL(
            "INSERT INTO local_servers VALUES (1, 'Kodi WebDAV', 'webdav', 'single', 'gdrive', 'Cine', '127.0.0.1', 8080, 1, 0, '', NULL, 'off', 100, 100)",
        )
        rawDb.version = 2
        rawDb.close()

        val migrated = Room.databaseBuilder(context, KiwaDatabase::class.java, dbName)
            .addMigrations(KiwaDatabase.MIGRATION_1_2, KiwaDatabase.MIGRATION_2_3)
            .allowMainThreadQueries()
            .build()
        try {
            val server = kotlinx.coroutines.runBlocking { migrated.localServerDao().findWithSourcesById(1L)?.server }
            assertEquals("Kodi WebDAV", server?.name)
            assertEquals("webdav", server?.protocol)
            assertEquals("", server?.dlnaUuid)
            assertEquals(300, server?.dlnaAnnounceIntervalSec)
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }
}
