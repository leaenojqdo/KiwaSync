package com.example.core.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import androidx.compose.runtime.Immutable

@Immutable
data class DeviceSnapshot(
    val deviceLabel: String,
    val androidVersionLabel: String,
    val primaryAbi: String,
    val supportedAbis: String,
    val arm64Ready: Boolean,
    val totalRamMb: Long,
    val availableRamMb: Long,
    val privateStorageFreeMb: Long,
)

class DeviceDiagnostics(
    private val context: Context,
) {
    fun captureSnapshot(): DeviceSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)

        val statFs = runCatching { StatFs(context.filesDir.absolutePath) }.getOrNull()
        val freeStorageMb = statFs?.let { it.availableBytes / BYTES_PER_MB } ?: 0L
        val abis = Build.SUPPORTED_ABIS.toList()

        return DeviceSnapshot(
            deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidVersionLabel = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            primaryAbi = abis.firstOrNull() ?: "unknown",
            supportedAbis = if (abis.isEmpty()) "unknown" else abis.joinToString(", "),
            arm64Ready = Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" },
            totalRamMb = memInfo.totalMem / BYTES_PER_MB,
            availableRamMb = memInfo.availMem / BYTES_PER_MB,
            privateStorageFreeMb = freeStorageMb,
        )
    }

    companion object {
        private const val BYTES_PER_MB = 1024L * 1024L
    }
}
