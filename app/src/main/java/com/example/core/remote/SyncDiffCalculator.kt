package com.example.core.remote

import androidx.compose.runtime.Immutable
import com.example.engine.RemoteEntry

/**
 * Pure Kotlin helpers to preview unidirectional `sync/sync` changes by diffing real
 * recursive `operations/list` snapshots of source and destination.
 */
@Immutable
data class SyncDiffPreview(
    val toDelete: List<RemoteEntry>,
    val toCopy: List<RemoteEntry>,
    val toUpdateOrCheck: List<RemoteEntry>,
    val unchangedCount: Int,
    val deletedTotalBytes: Long,
    val copyTotalBytes: Long,
    val isReliable: Boolean,
    val reliabilityNote: String,
)

object SyncDiffCalculator {

    /** A dry-run is executable only when stats are present, error-free and agree with the independent file diff. */
    fun isDryRunReliable(statsAvailable: Boolean, statsErrors: Int?, statsDeletes: Int?, expectedFileDeletes: Int): Boolean =
        statsAvailable && statsErrors == 0 && statsDeletes != null && statsDeletes == expectedFileDeletes

    fun compute(
        srcEntries: List<RemoteEntry>,
        dstEntries: List<RemoteEntry>,
    ): SyncDiffPreview {
        val srcFiles = srcEntries.filter { !it.isDir }.associateBy { normalizeKey(it.path) }
        val dstFiles = dstEntries.filter { !it.isDir }.associateBy { normalizeKey(it.path) }

        val toDelete = dstFiles.entries
            .filter { (key, _) -> key !in srcFiles }
            .map { it.value }
            .sortedBy { it.path.lowercase() }

        val toCopy = mutableListOf<RemoteEntry>()
        val toUpdateOrCheck = mutableListOf<RemoteEntry>()
        var unchanged = 0

        for ((key, srcEntry) in srcFiles) {
            val dstEntry = dstFiles[key]
            when {
                dstEntry == null -> toCopy += srcEntry
                srcEntry.size != dstEntry.size -> toUpdateOrCheck += srcEntry
                else -> unchanged++
            }
        }

        toCopy.sortBy { it.path.lowercase() }
        toUpdateOrCheck.sortBy { it.path.lowercase() }

        return SyncDiffPreview(
            toDelete = toDelete,
            toCopy = toCopy,
            toUpdateOrCheck = toUpdateOrCheck,
            unchangedCount = unchanged,
            deletedTotalBytes = toDelete.sumOf { it.size.coerceAtLeast(0L) },
            copyTotalBytes = (toCopy + toUpdateOrCheck).sumOf { it.size.coerceAtLeast(0L) },
            isReliable = true,
            reliabilityNote = "Diferencia calculada a partir del listado recursivo real de origen y destino.",
        )
    }

    private fun normalizeKey(path: String): String =
        path.trim().replace('\\', '/').trim('/')
}
