package com.example.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.KiwaSyncApplication
import com.example.core.storage.CacheManager
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

/**
 * Periodic 24-hour background maintenance worker that cleans aged or over-limit temporary files
 * (`filesDir/rclone/temp`, `cacheDir/open_preview`, and aged `cacheDir/updates` APKs).
 *
 * Strictly safe:
 * - No permanent service, no network requirement, battery-not-low constraint.
 * - Uses `ExistingPeriodicWorkPolicy.KEEP` to avoid duplicate/rescheduled spam.
 * - Protects active transfer staging paths and files currently opened/in grace period.
 * - Never touches VFS server caches (managed per-server) or permanent SAF downloads.
 */
class CacheCleanupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? KiwaSyncApplication ?: return Result.success()
        val container = app.container
        val prefs = container.preferencesRepository.preferences.first()
        if (!prefs.autoCacheCleanupEnabled) {
            return Result.success()
        }

        val activeTaskPaths = runCatching {
            container.database.transferTaskDao().getActiveStagedPaths().toSet()
        }.getOrDefault(emptySet())
        val activeDownloadPaths = runCatching {
            container.database.transferTaskDao().getInFlight()
                .asSequence()
                .filter { it.direction == "REMOTE_TO_LOCAL" && it.state == "UPLOADING" }
                .map { File(container.configVault.tempDir, "dl_${it.id}.part").canonicalPath }
                .toSet()
        }.getOrDefault(emptySet())
        val activeOpenPaths = container.activeTempRegistry.snapshotProtectedPaths()
        val protectedPaths = activeTaskPaths + activeDownloadPaths + activeOpenPaths

        val res = container.cacheManager.cleanupTemporaryCaches(
            maxTempBytes = prefs.tempCacheLimitMb * CacheManager.BYTES_PER_MIB,
            maxAgeMs = CacheManager.DEFAULT_MAX_AGE_MS,
            protectedPaths = protectedPaths,
        )
        container.preferencesRepository.setLastCacheCleanupEpochMs(res.timestampEpochMs)

        if (res.removedFiles > 0) {
            container.appendLog(
                level = "INFO",
                tag = "Cache",
                message = "Limpieza automática: ${res.removedFiles} temporales eliminados " +
                    "(${res.freedBytes} B liberados, ${res.skippedProtectedCount} protegidos).",
            )
        }
        return Result.success()
    }

    companion object {
        const val UNIQUE_WORK_NAME = "kiwasync_periodic_cache_cleanup"

        fun schedulePeriodic(context: Context) {
            // ContentProviders (WorkManagerInitializer) run before Application.onCreate() on Android devices,
            // while Robolectric unit tests skip them unless explicitly initialized.
            if (!WorkManager.isInitialized()) return
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<CacheCleanupWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
