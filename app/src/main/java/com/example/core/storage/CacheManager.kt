package com.example.core.storage

import androidx.compose.runtime.Immutable
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Thread-safe registry tracking temporary files that must NOT be deleted by background or manual
 * cache cleanup (e.g., an active remote file preview download or a file handed off to an external
 * viewer within its grace window).
 */
class ActiveTempFileRegistry(
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val leases = ConcurrentHashMap<String, Long>()

    fun markInUse(file: File) {
        leases[canonicalKey(file)] = Long.MAX_VALUE
    }

    fun markGracePeriod(file: File, graceMs: Long = DEFAULT_VIEWER_GRACE_MS) {
        val safeGrace = graceMs.coerceAtLeast(0L)
        val now = clockMs()
        val expiresAt = if (Long.MAX_VALUE - now < safeGrace) Long.MAX_VALUE else now + safeGrace
        leases[canonicalKey(file)] = expiresAt
    }

    fun release(file: File) {
        leases.remove(canonicalKey(file))
    }

    fun isProtected(file: File, nowMs: Long = clockMs()): Boolean {
        val key = canonicalKey(file)
        val expiresAt = leases[key] ?: return false
        if (expiresAt > nowMs) return true
        leases.remove(key, expiresAt)
        return false
    }

    fun snapshotProtectedPaths(nowMs: Long = clockMs()): Set<String> {
        val result = mutableSetOf<String>()
        val iterator = leases.entries.iterator()
        while (iterator.hasNext()) {
            val (path, expiresAt) = iterator.next()
            if (expiresAt > nowMs) {
                result.add(path)
            } else {
                iterator.remove()
            }
        }
        return result
    }

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    companion object {
        const val DEFAULT_VIEWER_GRACE_MS: Long = 15L * 60L * 1000L // 15 minutos
    }
}

@Immutable
data class DirectoryMeasurement(
    val bytes: Long,
    val fileCount: Int,
    val present: Boolean,
    val readable: Boolean,
)

@Immutable
data class StorageBreakdown(
    val appTempBytes: Long,
    val appTempFileCount: Int,
    val openPreviewBytes: Long,
    val openPreviewFileCount: Int,
    val updatesBytes: Long,
    val updatesFileCount: Int,
    val vfsCacheBytes: Long,
    val vfsCacheFileCount: Int,
    val vfsPresent: Boolean,
    val vfsMeasured: Boolean,
    val tempLimitBytes: Long,
    val lastCleanupEpochMs: Long,
    val protectedCount: Int,
) {
    val totalManagedTempBytes: Long
        get() = appTempBytes + openPreviewBytes

    val totalManagedTempFileCount: Int
        get() = appTempFileCount + openPreviewFileCount
}

data class CacheCleanupResult(
    val removedFiles: Int,
    val freedBytes: Long,
    val skippedProtectedCount: Int,
    val remainingManagedTempBytes: Long,
    val timestampEpochMs: Long,
)

/**
 * Manages KiwaSync's temporary storage across strictly separated categories:
 *
 * 1. App temporary staging cache (`filesDir/rclone/temp` — `TMPDIR` / `RCLONE_TEMP_DIR`).
 * 2. Remote file preview cache (`cacheDir/open_preview` — temporary downloads for «Abrir», with `.nomedia`).
 * 3. App updates cache (`cacheDir/updates` — downloaded APKs for installation).
 * 4. Local server VFS cache (`cacheDir/vfs`, `cacheDir/vfsMeta`, `cacheDir/rclone/vfs`, `cacheDir/rclone/vfsMeta`
 *    — measured honestly, governed per-server by `VfsCachePreset` 256/512 MB and never conflated with
 *    the global app temporary cache limit).
 *
 * Permanent user downloads saved via SAF live outside these directories and are NEVER touched.
 */
class CacheManager(
    val appTempDir: File,
    val openPreviewDir: File,
    val updatesDir: File,
    val vfsCacheDirs: List<File>,
    val activeRegistry: ActiveTempFileRegistry = ActiveTempFileRegistry(),
) {
    constructor(
        appTempDir: File,
        cacheDir: File,
        activeRegistry: ActiveTempFileRegistry = ActiveTempFileRegistry(),
    ) : this(
        appTempDir = appTempDir,
        openPreviewDir = File(cacheDir, OPEN_PREVIEW_DIR_NAME),
        updatesDir = File(cacheDir, UPDATES_DIR_NAME),
        vfsCacheDirs = listOf(
            File(cacheDir, "vfs"),
            File(cacheDir, "vfsMeta"),
            File(cacheDir, "rclone/vfs"),
            File(cacheDir, "rclone/vfsMeta"),
        ),
        activeRegistry = activeRegistry,
    )

    fun prepareOpenPreviewDir(): File {
        if (!openPreviewDir.exists()) {
            openPreviewDir.mkdirs()
        }
        ensureNoMedia(openPreviewDir)
        return openPreviewDir
    }

    suspend fun measureBreakdown(
        protectedPaths: Set<String> = emptySet(),
        tempLimitMb: Int = DEFAULT_TEMP_LIMIT_MB,
        lastCleanupEpochMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis(),
    ): StorageBreakdown = withContext(Dispatchers.IO) {
        val normalizedProtected = normalizeProtectedSet(protectedPaths, nowMs)
        val appTemp = measureDir(appTempDir)
        val preview = measureDir(openPreviewDir)
        val updates = measureDir(updatesDir)

        var vfsBytes = 0L
        var vfsFiles = 0
        var vfsAnyPresent = false
        var vfsAllReadable = true
        vfsCacheDirs.forEach { dir ->
            val m = measureDir(dir)
            if (m.present) vfsAnyPresent = true
            if (m.present && !m.readable) vfsAllReadable = false
            vfsBytes += m.bytes
            vfsFiles += m.fileCount
        }

        StorageBreakdown(
            appTempBytes = appTemp.bytes,
            appTempFileCount = appTemp.fileCount,
            openPreviewBytes = preview.bytes,
            openPreviewFileCount = preview.fileCount,
            updatesBytes = updates.bytes,
            updatesFileCount = updates.fileCount,
            vfsCacheBytes = vfsBytes,
            vfsCacheFileCount = vfsFiles,
            vfsPresent = vfsAnyPresent,
            vfsMeasured = vfsAllReadable,
            tempLimitBytes = tempLimitMb.coerceIn(MIN_TEMP_LIMIT_MB, MAX_TEMP_LIMIT_MB) * BYTES_PER_MIB,
            lastCleanupEpochMs = lastCleanupEpochMs,
            protectedCount = normalizedProtected.size,
        )
    }

    suspend fun cleanupTemporaryCaches(
        maxTempBytes: Long = DEFAULT_TEMP_LIMIT_MB * BYTES_PER_MIB,
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        protectedPaths: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
        wipeAllInactive: Boolean = false,
    ): CacheCleanupResult = withContext(Dispatchers.IO) {
        val normalizedProtected = normalizeProtectedSet(protectedPaths, nowMs)
        val managedRoots = listOf(appTempDir, openPreviewDir)
        var removedFiles = 0
        var freedBytes = 0L
        var skippedProtected = 0

        data class Candidate(val file: File, val length: Long, val lastModified: Long, val key: String)

        val remainingCandidates = mutableListOf<Candidate>()
        var protectedBytes = 0L

        // Pass 1: Delete inactive files exceeding maxAgeMs (or all inactive files if manual wipe).
        managedRoots.forEach { root ->
            if (!root.exists()) return@forEach
            val files = root.walkBottomUp().filter { it.isFile && it.name != NO_MEDIA_FILE_NAME }.toList()
            for (file in files) {
                val key = canonicalKey(file)
                val len = runCatching { file.length() }.getOrDefault(0L).coerceAtLeast(0L)
                if (normalizedProtected.contains(key) || activeRegistry.isProtected(file, nowMs)) {
                    skippedProtected++
                    protectedBytes += len
                    continue
                }
                val lastMod = runCatching { file.lastModified() }.getOrDefault(0L)
                val ageMs = (nowMs - lastMod).coerceAtLeast(0L)
                if (wipeAllInactive || ageMs > maxAgeMs) {
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        removedFiles++
                        freedBytes += len
                    }
                } else {
                    remainingCandidates.add(Candidate(file, len, lastMod, key))
                }
            }
        }

        // Pass 2: Enforce global temporary cache cap using oldest-modified eviction (LRU approximation).
        var currentTotalBytes = protectedBytes + remainingCandidates.sumOf { it.length }
        if (maxTempBytes >= 0L && currentTotalBytes > maxTempBytes) {
            val ordered = remainingCandidates.sortedBy { it.lastModified }
            for (candidate in ordered) {
                if (currentTotalBytes <= maxTempBytes) break
                if (normalizedProtected.contains(candidate.key) || activeRegistry.isProtected(candidate.file, nowMs)) {
                    skippedProtected++
                    continue
                }
                if (runCatching { candidate.file.delete() }.getOrDefault(false)) {
                    removedFiles++
                    freedBytes += candidate.length
                    currentTotalBytes = (currentTotalBytes - candidate.length).coerceAtLeast(0L)
                }
            }
        }

        // Pass 3: Clean stale downloaded APK updates in cacheDir/updates (never active previews or VFS).
        if (updatesDir.exists()) {
            val apkFiles = updatesDir.walkBottomUp().filter { it.isFile && it.name != NO_MEDIA_FILE_NAME }.toList()
            for (file in apkFiles) {
                val key = canonicalKey(file)
                if (normalizedProtected.contains(key) || activeRegistry.isProtected(file, nowMs)) {
                    skippedProtected++
                    continue
                }
                val lastMod = runCatching { file.lastModified() }.getOrDefault(0L)
                val ageMs = (nowMs - lastMod).coerceAtLeast(0L)
                if (wipeAllInactive || ageMs > maxAgeMs) {
                    val len = runCatching { file.length() }.getOrDefault(0L).coerceAtLeast(0L)
                    if (runCatching { file.delete() }.getOrDefault(false)) {
                        removedFiles++
                        freedBytes += len
                    }
                }
            }
        }

        // Keep directory tree tidy: remove empty subdirectories (never delete root dirs or .nomedia).
        managedRoots.forEach { pruneEmptySubdirs(it) }

        CacheCleanupResult(
            removedFiles = removedFiles,
            freedBytes = freedBytes,
            skippedProtectedCount = skippedProtected,
            remainingManagedTempBytes = measureDir(appTempDir).bytes + measureDir(openPreviewDir).bytes,
            timestampEpochMs = nowMs,
        )
    }

    private fun normalizeProtectedSet(external: Set<String>, nowMs: Long): Set<String> {
        val result = mutableSetOf<String>()
        external.forEach { raw ->
            if (raw.isNotBlank()) {
                result.add(runCatching { File(raw).canonicalPath }.getOrDefault(raw))
            }
        }
        result.addAll(activeRegistry.snapshotProtectedPaths(nowMs))
        return result
    }

    private fun measureDir(dir: File): DirectoryMeasurement {
        if (!dir.exists()) {
            return DirectoryMeasurement(bytes = 0L, fileCount = 0, present = false, readable = true)
        }
        if (!dir.canRead()) {
            return DirectoryMeasurement(bytes = 0L, fileCount = 0, present = true, readable = false)
        }
        var totalBytes = 0L
        var fileCount = 0
        var readable = true
        runCatching {
            dir.walkTopDown()
                .onFail { _, _ -> readable = false }
                .forEach { file ->
                    if (file.isFile && file.name != NO_MEDIA_FILE_NAME) {
                        totalBytes += runCatching { file.length() }.getOrDefault(0L).coerceAtLeast(0L)
                        fileCount++
                    }
                }
        }.onFailure {
            readable = false
        }
        return DirectoryMeasurement(
            bytes = totalBytes,
            fileCount = fileCount,
            present = true,
            readable = readable,
        )
    }

    private fun pruneEmptySubdirs(root: File) {
        if (!root.exists() || !root.isDirectory) return
        root.walkBottomUp().forEach { dir ->
            if (dir.isDirectory && dir != root) {
                val children = dir.listFiles()
                if (children != null && children.isEmpty()) {
                    runCatching { dir.delete() }
                }
            }
        }
    }

    private fun canonicalKey(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    companion object {
        const val OPEN_PREVIEW_DIR_NAME = "open_preview"
        const val UPDATES_DIR_NAME = "updates"
        const val NO_MEDIA_FILE_NAME = ".nomedia"
        const val BYTES_PER_MIB = 1024L * 1024L
        const val MIN_TEMP_LIMIT_MB = 64
        const val DEFAULT_TEMP_LIMIT_MB = 256
        const val MAX_TEMP_LIMIT_MB = 512
        const val DEFAULT_MAX_AGE_MS = 24L * 60L * 60L * 1000L // 24 horas

        val ALLOWED_TEMP_LIMIT_OPTIONS_MB: List<Int> = listOf(64, 128, 256, 512)

        fun ensureNoMedia(dir: File) {
            val noMedia = File(dir, NO_MEDIA_FILE_NAME)
            if (!noMedia.exists()) {
                try {
                    noMedia.createNewFile()
                } catch (_: IOException) {
                    // Best-effort: failure should not block preview creation.
                }
            }
        }
    }
}
