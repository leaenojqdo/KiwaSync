package com.example.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CacheManagerAndOpenerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var appTempDir: File
    private lateinit var cacheRootDir: File
    private lateinit var permanentSafDir: File
    private lateinit var registry: ActiveTempFileRegistry
    private lateinit var cacheManager: CacheManager
    private var fakeClockMs: Long = 1_760_000_000_000L

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        appTempDir = tempFolder.newFolder("rclone_temp")
        cacheRootDir = tempFolder.newFolder("app_cache")
        permanentSafDir = tempFolder.newFolder("permanent_saf_downloads")
        registry = ActiveTempFileRegistry(clockMs = { fakeClockMs })
        cacheManager = CacheManager(
            appTempDir = appTempDir,
            cacheDir = cacheRootDir,
            activeRegistry = registry,
        )
    }

    @Test
    fun `detectMimeType prefers specific server mime and falls back on extension`() {
        assertEquals("application/pdf", RemoteFileOpener.detectMimeType("doc.bin", "application/pdf; charset=utf-8"))
        assertEquals("video/x-matroska", RemoteFileOpener.detectMimeType("pelicula.mkv", "application/octet-stream"))
        assertEquals("image/jpeg", RemoteFileOpener.detectMimeType("FOTO.JPG", ""))
        assertEquals("audio/flac", RemoteFileOpener.detectMimeType("track.flac", "inode/directory"))
        assertEquals("application/octet-stream", RemoteFileOpener.detectMimeType("archivo_sin_ext", null))
    }

    @Test
    fun `buildSafeTempFileName produces distinct names for separate open sessions`() {
        val first = RemoteFileOpener.buildSafeTempFileName("video.mp4", "remote:path:open-1")
        val second = RemoteFileOpener.buildSafeTempFileName("video.mp4", "remote:path:open-2")
        assertFalse(first == second)
        assertTrue(first.endsWith(".mp4"))
        assertTrue(second.endsWith(".mp4"))
    }

    @Test
    fun `buildSafeTempFileName removes traversal and preserves extension`() {
        val safe = RemoteFileOpener.buildSafeTempFileName("../../secreto/mi video:final.mp4", "drive:videos/mi video.mp4")
        assertFalse(safe.contains(".."))
        assertFalse(safe.contains('/'))
        assertFalse(safe.contains('\\'))
        assertTrue(safe.endsWith(".mp4"))
    }

    @Test
    fun `buildContentUri returns content uri via FileProvider and rejects traversal`() {
        val previewDir = File(context.cacheDir, CacheManager.OPEN_PREVIEW_DIR_NAME).apply { mkdirs() }
        val insideFile = File(previewDir, "nota_test.pdf").apply { writeText("pdf-data") }
        try {
            val uri = RemoteFileOpener.buildContentUri(context, previewDir, insideFile)
            assertEquals("content", uri.scheme)
            assertEquals("${context.packageName}.fileprovider", uri.authority)

            val intent = RemoteFileOpener.buildViewIntent(uri, "application/pdf")
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertEquals("application/pdf", intent.type)
        } finally {
            insideFile.delete()
        }

        val outsideFile = File(context.filesDir, "outside.pdf").apply { writeText("nope") }
        try {
            RemoteFileOpener.buildContentUri(context, previewDir, outsideFile)
            fail("Expected IllegalArgumentException for file outside open_preview")
        } catch (_: IllegalArgumentException) {
            // Expected
        } finally {
            outsideFile.delete()
        }

        try {
            RemoteFileOpener.buildViewIntent(Uri.parse("file:///sdcard/test.pdf"), "application/pdf")
            fail("Expected IllegalArgumentException for file:// URI")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }

    @Test
    fun `cleanup deletes old temps protects active and grace files and ignores permanent downloads`() = runTest {
        val previewDir = cacheManager.prepareOpenPreviewDir()
        assertTrue(File(previewDir, CacheManager.NO_MEDIA_FILE_NAME).exists())

        val oldMs = fakeClockMs - (CacheManager.DEFAULT_MAX_AGE_MS + 60_000L)
        val freshMs = fakeClockMs - 10_000L

        val oldInactive = writeFile(previewDir, "old_preview.pdf", 128, oldMs)
        val freshInactive = writeFile(appTempDir, "fresh.part", 128, freshMs)
        val oldProtectedTask = writeFile(appTempDir, "dl_active.part", 128, oldMs)
        val oldInUsePreview = writeFile(previewDir, "in_use.mp4", 128, oldMs)
        val oldGracePreview = writeFile(previewDir, "grace.jpg", 128, oldMs)
        val permanentFile = writeFile(permanentSafDir, "keep_forever.mkv", 256, oldMs)

        registry.markInUse(oldInUsePreview)
        registry.markGracePeriod(oldGracePreview, graceMs = 15L * 60L * 1000L)

        val result = cacheManager.cleanupTemporaryCaches(
            maxTempBytes = 10L * 1024L,
            maxAgeMs = CacheManager.DEFAULT_MAX_AGE_MS,
            protectedPaths = setOf(oldProtectedTask.canonicalPath),
            nowMs = fakeClockMs,
        )

        assertEquals(1, result.removedFiles)
        assertFalse(oldInactive.exists())
        assertTrue(freshInactive.exists())
        assertTrue(oldProtectedTask.exists())
        assertTrue(oldInUsePreview.exists())
        assertTrue(oldGracePreview.exists())
        assertTrue(permanentFile.exists())
        assertTrue(File(previewDir, CacheManager.NO_MEDIA_FILE_NAME).exists())

        // After grace window expires, grace file becomes eligible for cleanup.
        fakeClockMs += 16L * 60L * 1000L
        val afterGrace = cacheManager.cleanupTemporaryCaches(
            maxTempBytes = 10L * 1024L,
            maxAgeMs = CacheManager.DEFAULT_MAX_AGE_MS,
            protectedPaths = setOf(oldProtectedTask.canonicalPath),
            nowMs = fakeClockMs,
        )
        assertEquals(1, afterGrace.removedFiles)
        assertFalse(oldGracePreview.exists())
        assertTrue(oldInUsePreview.exists())
        assertTrue(permanentFile.exists())
    }

    @Test
    fun `manual wipe preserves active remote download part files`() = runTest {
        val activeDownload = writeFile(appTempDir, "dl_123.part", 512, fakeClockMs - 60_000L)
        val inactiveTemp = writeFile(appTempDir, "orphan.part", 256, fakeClockMs - 60_000L)
        registry.markInUse(activeDownload)
        val result = cacheManager.cleanupTemporaryCaches(
            maxTempBytes = 0L,
            maxAgeMs = CacheManager.DEFAULT_MAX_AGE_MS,
            nowMs = fakeClockMs,
            wipeAllInactive = true,
        )
        assertTrue(activeDownload.exists())
        assertFalse(inactiveTemp.exists())
        assertEquals(1, result.skippedProtectedCount)
        assertEquals(1, result.removedFiles)
    }

    @Test
    fun `cleanup enforces size limit with oldest-first eviction`() = runTest {
        val previewDir = cacheManager.prepareOpenPreviewDir()
        val f1 = writeFile(previewDir, "oldest.bin", 100, fakeClockMs - 30_000L)
        val f2 = writeFile(previewDir, "middle.bin", 100, fakeClockMs - 20_000L)
        val f3 = writeFile(previewDir, "newest.bin", 100, fakeClockMs - 10_000L)

        val result = cacheManager.cleanupTemporaryCaches(
            maxTempBytes = 200L,
            maxAgeMs = CacheManager.DEFAULT_MAX_AGE_MS,
            nowMs = fakeClockMs,
        )

        assertEquals(1, result.removedFiles)
        assertFalse(f1.exists())
        assertTrue(f2.exists())
        assertTrue(f3.exists())
        assertEquals(200L, result.remainingManagedTempBytes)
    }

    @Test
    fun `measureBreakdown reports separate categories honestly`() = runTest {
        val previewDir = cacheManager.prepareOpenPreviewDir()
        writeFile(appTempDir, "stage.part", 500, fakeClockMs)
        writeFile(previewDir, "doc.pdf", 300, fakeClockMs)
        val updatesDir = File(cacheRootDir, CacheManager.UPDATES_DIR_NAME).apply { mkdirs() }
        writeFile(updatesDir, "kiwasync.apk", 900, fakeClockMs)

        val emptyVfsBreakdown = cacheManager.measureBreakdown(tempLimitMb = 128, lastCleanupEpochMs = 42L)
        assertEquals(500L, emptyVfsBreakdown.appTempBytes)
        assertEquals(1, emptyVfsBreakdown.appTempFileCount)
        assertEquals(300L, emptyVfsBreakdown.openPreviewBytes)
        assertEquals(1, emptyVfsBreakdown.openPreviewFileCount)
        assertEquals(900L, emptyVfsBreakdown.updatesBytes)
        assertFalse(emptyVfsBreakdown.vfsPresent)
        assertEquals(0L, emptyVfsBreakdown.vfsCacheBytes)
        assertEquals(128L * CacheManager.BYTES_PER_MIB, emptyVfsBreakdown.tempLimitBytes)
        assertEquals(42L, emptyVfsBreakdown.lastCleanupEpochMs)

        val vfsDir = File(cacheRootDir, "vfs").apply { mkdirs() }
        writeFile(vfsDir, "chunk.bin", 1200, fakeClockMs)
        val withVfs = cacheManager.measureBreakdown(tempLimitMb = 256)
        assertTrue(withVfs.vfsPresent)
        assertTrue(withVfs.vfsMeasured)
        assertEquals(1200L, withVfs.vfsCacheBytes)
        assertEquals(1, withVfs.vfsCacheFileCount)
    }

    private fun writeFile(dir: File, name: String, size: Int, lastModifiedMs: Long): File {
        val file = File(dir, name)
        file.writeBytes(ByteArray(size) { 1 })
        file.setLastModified(lastModifiedMs)
        return file
    }
}
