package com.example.core.remote

import com.example.engine.RcloneRpcException
import com.example.engine.RemoteEntry
import com.example.feature.remotes.RemoteHealthStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RemotePathAndSyncDiffTest {

    @Test
    fun `buildRcloneFs preserves logical root without hardcoded prefixes`() {
        assertEquals("Mi Drive:", RemotePathUtils.buildRcloneFs("Mi Drive"))
        assertEquals("Mi Drive:", RemotePathUtils.buildRcloneFs("Mi Drive:"))
        assertEquals("Mi Drive:", RemotePathUtils.buildRcloneFs("  Mi Drive:  ", "/"))
        assertEquals("Mi Drive:v-data/Películas", RemotePathUtils.buildRcloneFs("Mi Drive", "/v-data/Películas/"))
    }

    @Test
    fun `formatRemoteDisplayPath renders readable root and subfolders`() {
        assertEquals("Mi Drive:/", RemotePathUtils.formatRemoteDisplayPath("Mi Drive", ""))
        assertEquals("Mi Drive:/", RemotePathUtils.formatRemoteDisplayPath("Mi Drive:", "/"))
        assertEquals(
            "Mi Drive:/v-data/Películas",
            RemotePathUtils.formatRemoteDisplayPath("Mi Drive", "v-data/Películas"),
        )
        assertEquals(
            "NAS:/Backups/Fotos",
            RemotePathUtils.formatRemoteDisplayFromFs("NAS:Backups/Fotos"),
        )
    }

    @Test
    fun `normalizeRelativePath rejects dot and traversal segments`() {
        listOf("../secret", "a/../../b", ".", "folder/./file").forEach { bad ->
            try {
                RemotePathUtils.normalizeRelativePath(bad)
                fail("Expected IllegalArgumentException for '$bad'")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        }
        assertEquals("a/b/c", RemotePathUtils.normalizeRelativePath("\\a//b\\c/"))
    }

    @Test
    fun `folder navigation join and parentPath return to logical root`() {
        val level1 = RemotePathUtils.joinRemotePath("", "Fotos")
        val level2 = RemotePathUtils.joinRemotePath(level1, "2026/Viaje")
        assertEquals("Fotos", level1)
        assertEquals("Fotos/2026/Viaje", level2)
        assertEquals("Fotos/2026", RemotePathUtils.parentPath(level2))
        assertEquals("Fotos", RemotePathUtils.parentPath("Fotos/2026"))
        assertEquals("", RemotePathUtils.parentPath("Fotos"))
        assertEquals("", RemotePathUtils.parentPath(""))
    }

    @Test
    fun `classifyListError surfaces auth expired and permission errors explicitly`() {
        val authErr = RcloneRpcException(500, "oauth2: token expired and refresh token is not set (invalid_grant)")
        assertEquals(RemoteHealthStatus.AUTH_EXPIRED, RemotePathUtils.classifyListError(authErr))
        assertTrue(
            RemotePathUtils.userFriendlyErrorHint(RemoteHealthStatus.AUTH_EXPIRED)
                .contains("Reconectar"),
        )

        val permErr = RcloneRpcException(403, "403 Forbidden: insufficientPermissions")
        assertEquals(RemoteHealthStatus.PERMISSION_DENIED, RemotePathUtils.classifyListError(permErr))

        val netErr = RcloneRpcException(500, "dial tcp: lookup www.googleapis.com: no such host")
        assertEquals(RemoteHealthStatus.NETWORK_ERROR, RemotePathUtils.classifyListError(netErr))

        val cfgErr = RcloneRpcException(500, "didn't find section in config file")
        assertEquals(RemoteHealthStatus.CONFIG_ERROR, RemotePathUtils.classifyListError(cfgErr))
    }

    @Test
    fun `syncDiffCalculator computes deletions copies updates and unchanged accurately`() {
        val src = listOf(
            entry("dir", isDir = true, size = 0),
            entry("same.jpg", size = 100),
            entry("new.pdf", size = 250),
            entry("changed.txt", size = 400),
        )
        val dst = listOf(
            entry("dir", isDir = true, size = 0),
            entry("old_dir", isDir = true, size = 0),
            entry("/same.jpg", size = 100),
            entry("changed.txt", size = 300),
            entry("orphan1.mp4", size = 1024),
            entry("sub\\orphan2.png", size = 512),
        )

        val diff = SyncDiffCalculator.compute(src, dst)
        assertTrue(diff.isReliable)
        assertEquals(listOf("orphan1.mp4", "sub\\orphan2.png"), diff.toDelete.map { it.path })
        assertEquals(1536L, diff.deletedTotalBytes)
        assertEquals(listOf("new.pdf"), diff.toCopy.map { it.path })
        assertEquals(listOf("changed.txt"), diff.toUpdateOrCheck.map { it.path })
        assertEquals(650L, diff.copyTotalBytes)
        assertEquals(1, diff.unchangedCount)
    }

    @Test
    fun `sync dry run requires stats and exact file delete count`() {
        assertTrue(SyncDiffCalculator.isDryRunReliable(true, 0, 2, 2))
        assertFalse(SyncDiffCalculator.isDryRunReliable(false, null, null, 2))
        assertFalse(SyncDiffCalculator.isDryRunReliable(true, 1, 2, 2))
        assertFalse(SyncDiffCalculator.isDryRunReliable(true, 0, 1, 2))
        assertFalse(SyncDiffCalculator.isDryRunReliable(true, 0, null, 0))
    }

    private fun entry(path: String, size: Long, isDir: Boolean = false) = RemoteEntry(
        path = path,
        name = path.substringAfterLast('/').substringAfterLast('\\'),
        size = size,
        mimeType = "",
        modTime = "2026-01-01T00:00:00Z",
        isDir = isDir,
        hashes = emptyMap(),
    )
}
