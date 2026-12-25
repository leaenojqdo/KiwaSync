package com.example.core.ui

import java.util.Locale

object FormatUtils {
    fun formatBytes(bytes: Long): String {
        val abs = if (bytes < 0L) 0L else bytes
        if (abs < 1024L) return "$abs B"
        val kb = abs / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatSpeed(bytesPerSec: Double): String {
        if (bytesPerSec <= 0.0) return "—"
        return "${formatBytes(bytesPerSec.toLong())}/s"
    }
}
