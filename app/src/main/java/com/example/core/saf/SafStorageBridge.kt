package com.example.core.saf

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.provider.DocumentsContract
import androidx.compose.runtime.Immutable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
data class SafDocumentEntry(
    val uri: String,
    val displayName: String,
    val relativePath: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val mimeType: String,
    val canDelete: Boolean,
)

data class StagingResult(
    val stagedFile: File,
    val bytesCopied: Long,
    val sha256Hex: String,
    val md5Hex: String,
    val sha1Hex: String,
)

class InsufficientStagingSpaceException(
    val requiredBytes: Long,
    val availableBytes: Long,
) : IOException(
    "Espacio temporal insuficiente: se necesitan ${requiredBytes / (1024 * 1024)} MB y solo hay ${availableBytes / (1024 * 1024)} MB disponibles.",
)

/**
 * Real Storage Access Framework bridge using [DocumentsContract] and [ContentResolver] streaming.
 * - Never treats `content://` URIs as POSIX paths.
 * - Never loads entire files into RAM (uses a bounded 64 KB buffer).
 * - Computes SHA-256, MD5, and SHA-1 in a single streaming pass during staging.
 * - Checks free private disk space with safety headroom before copying.
 */
class SafStorageBridge(
    private val context: Context,
) {
    private val resolver: ContentResolver = context.contentResolver

    fun persistTreePermission(treeUri: Uri): Boolean = runCatching {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        resolver.takePersistableUriPermission(treeUri, flags)
        true
    }.getOrElse {
        // Some providers only grant read permission (e.g., read-only archive folders)
        runCatching {
            resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
    }

    fun hasPersistedReadPermission(treeUri: Uri): Boolean {
        val target = treeUri.toString()
        return resolver.persistedUriPermissions.any { perm ->
            perm.uri.toString() == target && perm.isReadPermission
        }
    }

    fun releaseTreePermission(treeUri: Uri) {
        runCatching {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            resolver.releasePersistableUriPermission(treeUri, flags)
        }
    }

    fun resolveTreeDisplayName(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return treeUri.lastPathSegment ?: "Carpeta SAF"
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        return runCatching {
            resolver.query(docUri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: docId.substringAfterLast('/')
    }

    suspend fun enumerateFiles(treeUri: Uri, maxFiles: Int = 5_000): Result<List<SafDocumentEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!hasPersistedReadPermission(treeUri)) {
                    throw SecurityException("Permiso SAF revocado o no disponible para esta carpeta.")
                }
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val out = mutableListOf<SafDocumentEntry>()
                walkDirectory(treeUri, rootDocId, "", out, maxFiles)
                out
            }
        }

    private fun walkDirectory(
        treeUri: Uri,
        parentDocId: String,
        parentRelPath: String,
        out: MutableList<SafDocumentEntry>,
        maxFiles: Int,
    ) {
        if (out.size >= maxFiles) return
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )

        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            val flagsIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)

            while (cursor.moveToNext() && out.size < maxFiles) {
                val docId = if (idIdx >= 0) cursor.getString(idIdx) ?: continue else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: continue else continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val lastMod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                val flags = if (flagsIdx >= 0 && !cursor.isNull(flagsIdx)) cursor.getInt(flagsIdx) else 0

                val relPath = if (parentRelPath.isEmpty()) name else "$parentRelPath/$name"
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walkDirectory(treeUri, docId, relPath, out, maxFiles)
                } else {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val supportsDelete = (flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
                    out.add(
                        SafDocumentEntry(
                            uri = docUri.toString(),
                            displayName = name,
                            relativePath = relPath,
                            sizeBytes = size,
                            lastModified = lastMod,
                            mimeType = mime,
                            canDelete = supportsDelete,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Queries fresh metadata (size, lastModified, FLAG_SUPPORTS_DELETE) for a single SAF document URI
     * to guarantee the source did NOT change during upload before deleting.
     */
    suspend fun inspectDocumentMetadata(documentUri: Uri): SafDocumentEntry? = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )
        runCatching {
            resolver.query(documentUri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val name = cursor.getString(0).orEmpty()
                val mime = cursor.getString(1).orEmpty()
                val size = if (!cursor.isNull(2)) cursor.getLong(2) else -1L
                val lastMod = if (!cursor.isNull(3)) cursor.getLong(3) else 0L
                val flags = if (!cursor.isNull(4)) cursor.getInt(4) else 0
                SafDocumentEntry(
                    uri = documentUri.toString(),
                    displayName = name,
                    relativePath = name,
                    sizeBytes = size,
                    lastModified = lastMod,
                    mimeType = mime,
                    canDelete = (flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0,
                )
            }
        }.getOrNull()
    }

    fun availableStagingBytes(tempDir: File): Long {
        if (!tempDir.exists()) tempDir.mkdirs()
        return runCatching { StatFs(tempDir.absolutePath).availableBytes }.getOrDefault(0L)
    }

    /**
     * Copies a SAF document to private staging via 64 KB streaming buffers while hashing in one pass.
     * Reserves safety headroom (100 MB or 10% of required size) to avoid filling internal storage.
     */
    suspend fun stageFileForUpload(
        documentUri: Uri,
        expectedSizeBytes: Long,
        tempDir: File,
        taskId: Long,
        onProgress: (Long) -> Unit = {},
    ): Result<StagingResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (!tempDir.exists()) tempDir.mkdirs()
            val headroom = maxOf(MIN_SAFETY_HEADROOM_BYTES, expectedSizeBytes / 10L)
            val required = expectedSizeBytes.coerceAtLeast(0L) + headroom
            val available = availableStagingBytes(tempDir)
            if (available < required) {
                throw InsufficientStagingSpaceException(requiredBytes = required, availableBytes = available)
            }

            val partFile = File(tempDir, "task_${taskId}.part")
            val finalFile = File(tempDir, "task_${taskId}.staged")

            val sha256 = MessageDigest.getInstance("SHA-256")
            val md5 = MessageDigest.getInstance("MD5")
            val sha1 = MessageDigest.getInstance("SHA-1")
            var totalCopied = 0L

            try {
                val input = resolver.openInputStream(documentUri)
                    ?: throw IOException("No se pudo abrir flujo de lectura SAF para $documentUri")
                input.use { stream ->
                    FileOutputStream(partFile).use { out ->
                        val buffer = ByteArray(STREAM_BUFFER_BYTES)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            sha256.update(buffer, 0, read)
                            md5.update(buffer, 0, read)
                            sha1.update(buffer, 0, read)
                            totalCopied += read
                            onProgress(totalCopied)
                        }
                        out.fd.sync()
                    }
                }
                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }
            } catch (e: Exception) {
                partFile.delete()
                throw e
            }

            StagingResult(
                stagedFile = finalFile,
                bytesCopied = totalCopied,
                sha256Hex = sha256.digest().toHexString(),
                md5Hex = md5.digest().toHexString(),
                sha1Hex = sha1.digest().toHexString(),
            )
        }
    }

    /**
     * Streams a local downloaded file into a chosen SAF destination tree, creating the document safely.
     */
    suspend fun writeFileToTree(
        treeUri: Uri,
        displayName: String,
        mimeType: String,
        sourceFile: File,
    ): Result<Uri> = withContext(Dispatchers.IO) {
        runCatching {
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            val createdUri = DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                mimeType.ifBlank { "application/octet-stream" },
                displayName,
            ) ?: throw IOException("El proveedor SAF no permitió crear '$displayName'")

            resolver.openOutputStream(createdUri)?.use { out ->
                sourceFile.inputStream().use { input ->
                    val buffer = ByteArray(STREAM_BUFFER_BYTES)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                    }
                }
            } ?: throw IOException("No se pudo abrir flujo de escritura SAF")
            createdUri
        }
    }

    suspend fun deleteDocument(documentUri: Uri): Result<Boolean> = withContext(Dispatchers.IO) {
        runCatching {
            DocumentsContract.deleteDocument(resolver, documentUri)
        }
    }

    private fun ByteArray.toHexString(): String = buildString(size * 2) {
        for (b in this@toHexString) {
            append(HEX_CHARS[(b.toInt() ushr 4) and 0x0F])
            append(HEX_CHARS[b.toInt() and 0x0F])
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024
        private const val MIN_SAFETY_HEADROOM_BYTES = 100L * 1024L * 1024L // 100 MB
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
