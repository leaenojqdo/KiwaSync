package com.example.provider

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import com.example.KiwaSyncApplication
import com.example.R
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Native Android [DocumentsProvider] exposing KiwaSync's active HTTP and WebDAV servers
 * directly inside Android's system document/folder picker (SAF).
 *
 * Security & lifecycle invariants:
 * - Protected by `android.permission.MANAGE_DOCUMENTS` in `AndroidManifest.xml`.
 * - Publishes ONLY currently active (`RUNNING`) HTTP and WebDAV servers (never DLNA or stopped ones).
 * - Embeds ZERO passwords, tokens, hosts, or secrets in URIs or document IDs.
 * - Serves files via [StorageManager.openProxyFileDescriptor] + [RemoteRangeProxyCallback]
 *   using HTTP `Range` reads without downloading entire files.
 * - Read-only (`FLAG_SUPPORTS_IS_CHILD` for `ACTION_OPEN_DOCUMENT_TREE`; rejects write modes).
 */
class KiwaDocumentsProvider : DocumentsProvider() {

    private val nextThreadIndex = AtomicInteger(0)
    private val poolLock = Any()
    private var proxyHandlers: List<Handler> = emptyList()

    @androidx.annotation.VisibleForTesting
    internal var backendOverrideForTest: KiwaSafBackend? = null

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val cols = projection ?: DEFAULT_ROOT_PROJECTION
        val cursor = MatrixCursor(cols)
        val ctx = context ?: return cursor
        val backend = resolveBackend(ctx) ?: return cursor

        val roots = runCatching { backend.listActiveRoots() }.getOrDefault(emptyList())
        val colSet = cols.toSet()
        for (root in roots) {
            cursor.newRow().apply {
                addIfPresent(colSet, Root.COLUMN_ROOT_ID, root.rootId)
                addIfPresent(colSet, Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_IS_CHILD)
                addIfPresent(colSet, Root.COLUMN_ICON, R.mipmap.ic_launcher_art)
                addIfPresent(colSet, Root.COLUMN_TITLE, root.title)
                addIfPresent(colSet, Root.COLUMN_SUMMARY, root.summary)
                addIfPresent(colSet, Root.COLUMN_DOCUMENT_ID, root.rootDocumentId)
                addIfPresent(colSet, Root.COLUMN_MIME_TYPES, "*/*")
            }
        }
        cursor.setNotificationUri(ctx.contentResolver, DocumentsContract.buildRootsUri(authority(ctx)))
        return cursor
    }

    @Throws(FileNotFoundException::class)
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val ctx = context ?: throw FileNotFoundException("Proveedor no inicializado.")
        val backend = requireBackend(ctx)
        val meta = try {
            backend.queryDocument(documentId)
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            throw FileNotFoundException(e.message ?: "No se pudo consultar el documento.")
        }

        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val cursor = MatrixCursor(cols)
        addDocumentRow(cursor, cols.toSet(), meta)
        return cursor
    }

    @Throws(FileNotFoundException::class)
    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val ctx = context ?: throw FileNotFoundException("Proveedor no inicializado.")
        val backend = requireBackend(ctx)
        val children = try {
            backend.queryChildDocuments(parentDocumentId)
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            throw FileNotFoundException(e.message ?: "No se pudo listar la carpeta.")
        }

        val cols = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val colSet = cols.toSet()
        val cursor = MatrixCursor(cols)
        for (child in children) {
            addDocumentRow(cursor, colSet, child)
        }
        cursor.setNotificationUri(
            ctx.contentResolver,
            DocumentsContract.buildChildDocumentsUri(authority(ctx), parentDocumentId),
        )
        return cursor
    }

    @Throws(FileNotFoundException::class)
    override fun getDocumentType(documentId: String): String {
        val ctx = context ?: throw FileNotFoundException("Proveedor no inicializado.")
        val backend = requireBackend(ctx)
        val meta = try {
            backend.queryDocument(documentId)
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            throw FileNotFoundException(e.message ?: "No se pudo determinar el tipo MIME.")
        }
        return meta.mimeType
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val ctx = context ?: return false
        val backend = resolveBackend(ctx) ?: return false
        return backend.isChildDocument(parentDocumentId, documentId)
    }

    @Throws(FileNotFoundException::class)
    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        if (mode != "r") {
            throw UnsupportedOperationException("Las raíces SAF de KiwaSync son de solo lectura.")
        }
        if (signal?.isCanceled == true) {
            throw FileNotFoundException("Apertura cancelada.")
        }
        val ctx = context ?: throw FileNotFoundException("Proveedor no inicializado.")
        val backend = requireBackend(ctx)
        val storageManager = ctx.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            ?: throw FileNotFoundException("StorageManager no disponible en este dispositivo.")

        val callback = try {
            backend.openProxyCallback(documentId)
        } catch (e: FileNotFoundException) {
            throw e
        } catch (e: IOException) {
            throw FileNotFoundException(e.message ?: "No se pudo abrir el archivo remoto.")
        }

        if (signal?.isCanceled == true) {
            callback.onRelease()
            throw FileNotFoundException("Apertura cancelada.")
        }
        signal?.setOnCancelListener {
            callback.onRelease()
        }

        return try {
            val pfd = storageManager.openProxyFileDescriptor(
                ParcelFileDescriptor.MODE_READ_ONLY,
                callback,
                nextProxyHandler(),
            )
            // After returning the PFD, Android FUSE owns callback.onRelease() on close.
            // Detach signal listener so callers canceling/recycling their open-signal never kill playback.
            signal?.setOnCancelListener(null)
            pfd
        } catch (e: IOException) {
            signal?.setOnCancelListener(null)
            callback.onRelease()
            throw FileNotFoundException(e.message ?: "No se pudo crear el descriptor virtual.")
        }
    }

    override fun shutdown() {
        synchronized(poolLock) {
            proxyHandlers.forEach { handler ->
                runCatching { handler.looper.quitSafely() }
            }
            proxyHandlers = emptyList()
        }
        super.shutdown()
    }

    private fun resolveBackend(ctx: Context): KiwaSafBackend? =
        backendOverrideForTest
            ?: (ctx.applicationContext as? KiwaSyncApplication)?.container?.safDocumentBackend

    private fun requireBackend(ctx: Context): KiwaSafBackend =
        resolveBackend(ctx) ?: throw FileNotFoundException("El servicio de servidores de KiwaSync no está listo.")

    /**
     * Bounded pool of 4 HandlerThreads so multiple apps can read files concurrently
     * without cross-blocking each other or spawning unbounded threads on low-RAM devices.
     */
    private fun nextProxyHandler(): Handler {
        synchronized(poolLock) {
            if (proxyHandlers.isEmpty()) {
                proxyHandlers = (0 until PROXY_THREAD_POOL_SIZE).map { idx ->
                    val thread = HandlerThread("KiwaSafProxyIO-$idx").apply {
                        isDaemon = true
                        start()
                    }
                    Handler(thread.looper)
                }
            }
            val index = Math.floorMod(nextThreadIndex.getAndIncrement(), proxyHandlers.size)
            return proxyHandlers[index]
        }
    }

    private fun addDocumentRow(cursor: MatrixCursor, colSet: Set<String>, meta: SafDocumentMeta) {
        cursor.newRow().apply {
            addIfPresent(colSet, Document.COLUMN_DOCUMENT_ID, meta.documentId)
            addIfPresent(colSet, Document.COLUMN_DISPLAY_NAME, meta.displayName)
            addIfPresent(colSet, Document.COLUMN_MIME_TYPE, meta.mimeType)
            addIfPresent(colSet, Document.COLUMN_SIZE, if (meta.sizeBytes >= 0L) meta.sizeBytes else null)
            addIfPresent(colSet, Document.COLUMN_LAST_MODIFIED, if (meta.lastModifiedMs >= 0L) meta.lastModifiedMs else null)
            addIfPresent(colSet, Document.COLUMN_FLAGS, 0)
        }
    }

    private fun MatrixCursor.RowBuilder.addIfPresent(
        colSet: Set<String>,
        columnName: String,
        value: Any?,
    ) {
        if (columnName in colSet) {
            add(columnName, value)
        }
    }

    companion object {
        private const val PROXY_THREAD_POOL_SIZE = 4

        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            Root.COLUMN_ROOT_ID,
            Root.COLUMN_FLAGS,
            Root.COLUMN_ICON,
            Root.COLUMN_TITLE,
            Root.COLUMN_SUMMARY,
            Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_MIME_TYPES,
        )

        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_FLAGS,
        )

        fun authority(context: Context): String = "${context.packageName}.documents"

        fun notifyRootsChanged(context: Context) {
            runCatching {
                val rootsUri = DocumentsContract.buildRootsUri(authority(context))
                context.contentResolver.notifyChange(rootsUri, null)
            }
        }
    }
}
