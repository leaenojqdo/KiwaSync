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
}
