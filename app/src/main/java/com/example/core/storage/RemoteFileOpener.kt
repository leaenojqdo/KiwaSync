package com.example.core.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest
import java.util.Locale

/**
 * Helpers for safely opening remote files after downloading them temporarily to
 * `cacheDir/open_preview/`:
 * - Accurate MIME detection (server metadata first, extension fallback second).
 * - Traversal-safe temporary filenames preserving original extensions.
 * - `content://` URI generation strictly through AndroidX `FileProvider` (never `file://`).
 * - Read-only `Intent.ACTION_VIEW` with `FLAG_GRANT_READ_URI_PERMISSION`.
 */
object RemoteFileOpener {

    private const val MIN_FREE_SPACE_RESERVE_BYTES: Long = 16L * 1024L * 1024L // 16 MiB
    private const val MAX_STEM_LENGTH = 64

    private val GENERIC_MIME_TYPES = setOf(
        "application/octet-stream",
        "binary/octet-stream",
        "inode/directory",
        "inode/x-empty",
        "unknown/unknown",
    )

    private val EXTENSION_MIME_FALLBACKS = mapOf(
        // Documents & text
        "pdf" to "application/pdf",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "log" to "text/plain",
        "csv" to "text/csv",
        "json" to "application/json",
        "xml" to "application/xml",
        "html" to "text/html",
        "htm" to "text/html",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "epub" to "application/epub+zip",
        // Images
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "bmp" to "image/bmp",
        "svg" to "image/svg+xml",
        "heic" to "image/heic",
        "heif" to "image/heif",
        "avif" to "image/avif",
        // Video
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "avi" to "video/x-msvideo",
        "mov" to "video/quicktime",
        "3gp" to "video/3gpp",
        "ts" to "video/mp2t",
        // Audio
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "opus" to "audio/opus",
        "wav" to "audio/wav",
        "wma" to "audio/x-ms-wma",
        // Archives
        "zip" to "application/zip",
        "7z" to "application/x-7z-compressed",
        "rar" to "application/vnd.rar",
        "tar" to "application/x-tar",
        "gz" to "application/gzip",
        // Android
        "apk" to "application/vnd.android.package-archive",
    )

    fun detectMimeType(fileName: String, serverMimeType: String? = null): String {
        val cleanedServer = serverMimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.ROOT)
        if (!cleanedServer.isNullOrBlank() && cleanedServer.contains('/') && cleanedServer !in GENERIC_MIME_TYPES) {
            return cleanedServer
        }
        val ext = extractExtension(fileName)
        if (ext.isNotEmpty()) {
            EXTENSION_MIME_FALLBACKS[ext]?.let { return it }
            val mapped = runCatching {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            }.getOrNull()
            if (!mapped.isNullOrBlank()) {
                return mapped.lowercase(Locale.ROOT)
            }
        }
        return "application/octet-stream"
    }

    fun extractExtension(fileName: String): String {
        val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        val dot = base.lastIndexOf('.')
        if (dot <= 0 || dot >= base.lastIndex) return ""
        return base.substring(dot + 1)
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }
            .take(12)
    }

    /**
     * Generates a safe filename inside `cacheDir/open_preview/` preventing path traversal,
     * preserving the original extension, and scoping collisions via a short SHA-256 hash suffix.
     */
    fun buildSafeTempFileName(rawName: String, uniqueKey: String): String {
        val leaf = rawName
            .replace('\\', '/')
            .substringAfterLast('/')
            .trim()
        val ext = extractExtension(leaf)
        val rawStem = if (ext.isNotEmpty() && leaf.length > ext.length + 1) {
            leaf.substring(0, leaf.lastIndexOf('.'))
        } else {
            leaf
        }
        val safeStem = rawStem
            .replace("..", "_")
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_', '-')
            .ifBlank { "archivo" }
            .take(MAX_STEM_LENGTH)

        val hash = sha256Short("$uniqueKey/$leaf")
        return if (ext.isNotEmpty()) {
            "${safeStem}_$hash.$ext"
        } else {
            "${safeStem}_$hash"
        }
    }

    /**
     * Builds a safe `content://` URI via AndroidX FileProvider.
     * Verifies [file] strictly resolves inside [previewDir] to prevent path traversal or leaks.
     */
    fun buildContentUri(context: Context, previewDir: File, file: File): Uri {
        val canonicalDir = previewDir.canonicalFile
        val canonicalFile = file.canonicalFile
        val dirPath = canonicalDir.path
        val filePath = canonicalFile.path
        require(filePath.startsWith(dirPath + File.separator)) {
            "El archivo temporal está fuera de open_preview."
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            canonicalFile,
        )
        check(uri.scheme == "content") { "URI inseguro generado: ${uri.scheme}" }
        return uri
    }

    /**
     * Builds a read-only `ACTION_VIEW` intent without credentials, tokens, or `file://` URIs.
     */
    fun buildViewIntent(uri: Uri, mimeType: String, addNewTaskFlag: Boolean = false): Intent {
        require(uri.scheme == "content") { "Solo se permiten URIs content:// para abrir archivos." }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType.ifBlank { "application/octet-stream" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (addNewTaskFlag) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }

    fun hasAvailableDiskSpace(
        dir: File,
        requiredBytes: Long,
        reserveBytes: Long = MIN_FREE_SPACE_RESERVE_BYTES,
    ): Boolean {
        val safeRequired = requiredBytes.coerceAtLeast(0L)
        val probeDir = if (dir.exists()) dir else dir.parentFile ?: dir
        val available = runCatching {
            StatFs(probeDir.absolutePath).availableBytes
        }.getOrNull() ?: return true // If filesystem probe fails, allow rclone to surface real IO error.
        return available >= safeRequired + reserveBytes
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return buildString(12) {
            for (i in 0 until 6) {
                append(String.format(Locale.US, "%02x", digest[i]))
            }
        }
    }
}
