package com.example.provider

import com.example.core.security.LogSanitizer
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.ServerProtocol
import com.example.core.storage.RemoteFileOpener
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.net.URI
import java.net.UnknownServiceException
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

data class SafServerEndpoint(
    val baseHttpUrl: HttpUrl,
    val protocol: ServerProtocol,
    val authHeaderValue: String? = null,
)

data class SafRemoteEntry(
    val name: String,
    val relativePath: String,
    val isDir: Boolean,
    val sizeBytes: Long, // -1 if unknown
    val lastModifiedMs: Long, // -1 if unknown
    val mimeType: String,
)

data class ContentRangeHeader(
    val start: Long,
    val endInclusive: Long,
    val totalLength: Long?, // null when server sends "*"
)

data class RangeProbeReport(
    val acceptsRanges: Boolean,
    val statusCode: Int,
    val contentRange: ContentRangeHeader?,
    val bytesReturned: Int,
)

/**
 * Redacted diagnostic telemetry event for SAF operations.
 * Deliberately contains ZERO passwords, tokens, hosts, or Authorization headers.
 */
data class SafDiagnosticEvent(
    val operation: String,
    val protocol: String,
    val offset: Long = -1L,
    val requestedBytes: Int = -1,
    val receivedBytes: Int = -1,
    val statusCode: Int = -1,
    val contentRange: String? = null,
    val contentLength: Long = -1L,
    val latencyMs: Long = -1L,
    val cacheHit: Boolean = false,
    val streamReused: Boolean = false,
    val error: String? = null,
)

/**
 * Live open-ended HTTP `206 Partial Content` stream kept open across sequential
 * `ProxyFileDescriptorCallback.onRead()` calls so `rclone serve` reuses a single
 * backend cloud stream per seek position instead of reopening it every 64–128 KiB.
 *
 * Always cancels the underlying OkHttp [Call] when closed before EOF so OkHttp
 * never drains remaining megabytes from a large file to keep the socket pooled.
 */
class SafRangeStream(
    val startOffset: Long,
    val endInclusive: Long,
    val totalLength: Long?,
    val statusCode: Int,
    val contentRangeHeader: String,
    val contentLengthHeader: Long,
    private val call: Call,
    private val response: Response,
    private val stream: InputStream,
    private val onFinished: (Call) -> Unit,
) : Closeable {
    var nextOffset: Long = startOffset
        private set

    val endExclusive: Long
        get() = if (endInclusive == Long.MAX_VALUE) Long.MAX_VALUE else endInclusive + 1L

    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    val isAtEnd: Boolean
        get() = nextOffset >= endExclusive

    @Throws(IOException::class)
    fun readUpTo(destination: ByteArray, destOffset: Int, maxBytes: Int): Int {
        if (closed.get()) throw IOException("Stream cerrado.")
        if (maxBytes <= 0 || isAtEnd) return 0
        val remaining = (endExclusive - nextOffset).coerceAtMost(maxBytes.toLong()).toInt()
        if (remaining <= 0) return 0

        var totalRead = 0
        while (totalRead < remaining) {
            val read = stream.read(destination, destOffset + totalRead, remaining - totalRead)
            if (read < 0) break
            if (read == 0) continue
            totalRead += read
            nextOffset += read.toLong()
        }
        return totalRead
    }

    @Throws(IOException::class)
    fun discardExactly(bytesToSkip: Long, scratch: ByteArray, onBytes: (ByteArray, Int, Long) -> Unit = { _, _, _ -> }): Boolean {
        var remaining = bytesToSkip
        while (remaining > 0L) {
            if (closed.get() || isAtEnd) return false
            val step = minOf(remaining, scratch.size.toLong(), (endExclusive - nextOffset)).toInt()
            if (step <= 0) return false
            val startPos = nextOffset
            val read = stream.read(scratch, 0, step)
            if (read < 0) return false
            if (read > 0) {
                nextOffset += read.toLong()
                remaining -= read.toLong()
                onBytes(scratch, read, startPos)
            }
        }
        return true
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            val reachedEnd = isAtEnd
            // Cancel before closing when unfinished so OkHttp aborts immediately
            // instead of draining hundreds of MB over loopback.
            if (!reachedEnd) {
                runCatching { call.cancel() }
            }
            runCatching { stream.close() }
            runCatching { response.close() }
            onFinished(call)
        }
    }
}

open class SafProviderException(message: String, cause: Throwable? = null) : IOException(message, cause)

class SafAuthException(message: String) : SafProviderException(message)

class SafRangeNotSupportedException(message: String) : SafProviderException(message)

/**
 * Real HTTP & WebDAV client talking exclusively to KiwaSync's own running `rclone serve`
 * instances over loopback (without opening new LAN access or downloading entire files).
 *
 * Strictly enforces:
 * - No redirects (`followRedirects(false)`) so Basic Auth credentials never leak.
 * - `retryOnConnectionFailure(false)` so failures surface quickly without hidden hangs.
 * - `Accept-Encoding: identity` on range requests and rejects unexpected compressed responses.
 * - Rejection of `200 OK` responses when a `Range` was requested (never silently downloads
 *   the whole file or serves bytes from offset 0!).
 * - Strict `Content-Range` validation on `206 Partial Content`.
 * - Open-ended streaming cursor support ([openRangeStream]) so sequential FUSE reads
 *   reuse a single HTTP/cloud stream just like direct WebDAV.
 */
class SafHttpRangeClient(
    private val client: OkHttpClient = defaultOkHttpClient(),
    private val metadataClient: OkHttpClient = defaultMetadataOkHttpClient(client),
    private val diagnostics: (SafDiagnosticEvent) -> Unit = {},
) {

    fun listChildren(
        endpoint: SafServerEndpoint,
        relativePath: String,
        onCallCreated: (Call) -> Unit = {},
        onCallFinished: (Call) -> Unit = {},
    ): List<SafRemoteEntry> {
        val normalized = SafDocumentId.normalizeAndValidatePath(relativePath)
        return when (endpoint.protocol) {
            ServerProtocol.WEBDAV -> listWebDavChildren(endpoint, normalized, onCallCreated, onCallFinished)
            ServerProtocol.HTTP -> listHttpChildren(endpoint, normalized, onCallCreated, onCallFinished)
            else -> throw SafProviderException("Protocolo no compatible con SAF: ${endpoint.protocol.displayName}")
        }
    }

    fun stat(
        endpoint: SafServerEndpoint,
        relativePath: String,
        rootDisplayName: String,
        onCallCreated: (Call) -> Unit = {},
        onCallFinished: (Call) -> Unit = {},
    ): SafRemoteEntry {
        val normalized = SafDocumentId.normalizeAndValidatePath(relativePath)
        if (normalized.isEmpty()) {
            return SafRemoteEntry(
                name = rootDisplayName,
                relativePath = "",
                isDir = true,
                sizeBytes = -1L,
                lastModifiedMs = -1L,
                mimeType = MIME_TYPE_DIR,
            )
        }
        return when (endpoint.protocol) {
            ServerProtocol.WEBDAV -> statWebDav(endpoint, normalized, onCallCreated, onCallFinished)
            ServerProtocol.HTTP -> statHttp(endpoint, normalized, onCallCreated, onCallFinished)
            else -> throw SafProviderException("Protocolo no compatible con SAF: ${endpoint.protocol.displayName}")
        }
    }

    /**
     * Opens a persistent HTTP `206 Partial Content` stream starting at [offset].
     *
     * When [maxLength] is `null`, sends open-ended `Range: bytes=offset-` so `rclone serve`
     * keeps one continuous cloud backend stream open for sequential playback (same speed profile
     * as direct WebDAV) while still supporting immediate cancellation on seek or close.
     *
     * Returns `null` strictly on EOF (HTTP `416` with `bytes <asterisk>/total` where `offset >= total`,
     * or empty 0-byte file). Always rejects `200 OK` with [SafRangeNotSupportedException].
     */
    fun openRangeStream(
        endpoint: SafServerEndpoint,
        relativePath: String,
        offset: Long,
        maxLength: Long? = null,
        expectedTotalSize: Long? = null,
        onCallCreated: (Call) -> Unit = {},
        onCallFinished: (Call) -> Unit = {},
    ): SafRangeStream? {
        require(offset >= 0L) { "offset negativo no permitido." }
        if (expectedTotalSize != null && expectedTotalSize >= 0L && offset >= expectedTotalSize) {
            return null
        }

        val normalized = SafDocumentId.normalizeAndValidatePath(relativePath)
        val url = buildItemUrl(endpoint.baseHttpUrl, normalized, trailingSlash = false)
        val rangeHeader = if (maxLength != null && maxLength > 0L) {
            val endInclusive = if (expectedTotalSize != null && expectedTotalSize > 0L) {
                minOf(offset + maxLength - 1L, expectedTotalSize - 1L)
            } else {
                offset + maxLength - 1L
            }
            "bytes=$offset-$endInclusive"
        } else {
            "bytes=$offset-"
        }

        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept-Encoding", "identity")
            .header("Range", rangeHeader)
        endpoint.authHeaderValue?.let { reqBuilder.header("Authorization", it) }

        val startedNs = System.nanoTime()
        val call = client.newCall(reqBuilder.build())
        onCallCreated(call)
        var handoffToStream = false
        try {
            val resp = try {
                call.execute()
            } catch (e: UnknownServiceException) {
                throw wrapCleartextIfBlocked(endpoint, e)
            }
            val latencyMs = elapsedMs(startedNs)
            val contentEncoding = resp.header("Content-Encoding")?.trim().orEmpty()
            val contentLength = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            val contentRangeRaw = resp.header("Content-Range")

            when (resp.code) {
                206 -> {
                    if (contentEncoding.isNotEmpty() && !contentEncoding.equals("identity", ignoreCase = true)) {
                        resp.close()
                        call.cancel()
                        throw SafRangeNotSupportedException(
                            "El servidor respondió con compresión '$contentEncoding' incompatible con lectura por offset.",
                        )
                    }
                    val cr = parseContentRange(contentRangeRaw)
                    if (cr == null || cr.start != offset || cr.endInclusive < cr.start) {
                        resp.close()
                        call.cancel()
                        throw SafRangeNotSupportedException(
                            "Content-Range inesperado ('$contentRangeRaw') para offset=$offset.",
                        )
                    }
                    val body = resp.body
                    if (body == null) {
                        resp.close()
                        return null
                    }
                    val expectedSliceLen = cr.endInclusive - cr.start + 1L
                    if (contentLength >= 0L && contentLength != expectedSliceLen) {
                        diagnostics(
                            SafDiagnosticEvent(
                                operation = "openStream_warn_cl",
                                protocol = endpoint.protocol.rcloneType,
                                offset = offset,
                                statusCode = 206,
                                contentRange = contentRangeRaw,
                                contentLength = contentLength,
                                latencyMs = latencyMs,
                                error = "Content-Length ($contentLength) != Content-Range ($expectedSliceLen)",
                            ),
                        )
                    }
                    diagnostics(
                        SafDiagnosticEvent(
                            operation = "openStream",
                            protocol = endpoint.protocol.rcloneType,
                            offset = offset,
                            requestedBytes = maxLength?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: -1,
                            statusCode = 206,
                            contentRange = contentRangeRaw,
                            contentLength = contentLength,
                            latencyMs = latencyMs,
                        ),
                    )
                    handoffToStream = true
                    return SafRangeStream(
                        startOffset = cr.start,
                        endInclusive = cr.endInclusive,
                        totalLength = cr.totalLength,
                        statusCode = 206,
                        contentRangeHeader = contentRangeRaw.orEmpty(),
                        contentLengthHeader = contentLength,
                        call = call,
                        response = resp,
                        stream = body.byteStream(),
                        onFinished = onCallFinished,
                    )
                }
                416 -> {
                    resp.use {
                        val eof = handleRangeNotSatisfiable(it, offset)
                        diagnostics(
                            SafDiagnosticEvent(
                                operation = "openStream_416",
                                protocol = endpoint.protocol.rcloneType,
                                offset = offset,
                                statusCode = 416,
                                contentRange = contentRangeRaw,
                                latencyMs = latencyMs,
                            ),
                        )
                        if (eof == 0) return null
                    }
                    return null
                }
                200 -> {
                    // Reject immediately WITHOUT reading the body!
                    val isEmptyFile = offset == 0L &&
                        ((expectedTotalSize == 0L && (contentLength == -1L || contentLength == 0L)) || contentLength == 0L)
                    call.cancel()
                    resp.close()
                    if (isEmptyFile) {
                        return null
                    }
                    diagnostics(
                        SafDiagnosticEvent(
                            operation = "openStream_reject_200",
                            protocol = endpoint.protocol.rcloneType,
                            offset = offset,
                            statusCode = 200,
                            contentLength = contentLength,
                            latencyMs = latencyMs,
                            error = "El servidor ignoró HTTP Range y devolvió 200 OK",
                        ),
                    )
                    throw SafRangeNotSupportedException(
                        "El servidor ${endpoint.protocol.displayName} ignoró la solicitud HTTP Range " +
                            "(respondió 200 OK en lugar de 206 Partial Content). No se descargó el archivo completo.",
                    )
                }
                401, 403 -> {
                    resp.close()
                    throw SafAuthException("Acceso denegado por el servidor (HTTP ${resp.code}). Verifica usuario y contraseña.")
                }
                404 -> {
                    resp.close()
                    throw FileNotFoundException("El archivo '$normalized' no existe en el servidor.")
                }
                else -> {
                    val code = resp.code
                    resp.close()
                    throw SafProviderException("Error HTTP $code al abrir '$normalized'.")
                }
            }
        } catch (e: IOException) {
            diagnostics(
                SafDiagnosticEvent(
                    operation = "openStream_error",
                    protocol = endpoint.protocol.rcloneType,
                    offset = offset,
                    latencyMs = elapsedMs(startedNs),
                    error = LogSanitizer.sanitize(e.message ?: e.javaClass.simpleName),
                ),
            )
            throw e
        } finally {
            if (!handoffToStream) {
                onCallFinished(call)
            }
        }
    }

    /**
     * Reads up to [requestedSize] bytes starting at [offset] via a single bounded HTTP `Range`.
     * Returns `0` strictly for EOF (including 0-byte empty files).
     * Never silently downloads the whole file when a server ignores `Range`.
     */
    fun readRange(
        endpoint: SafServerEndpoint,
        relativePath: String,
        offset: Long,
        requestedSize: Int,
        destination: ByteArray,
        expectedTotalSize: Long?,
        onCallCreated: (Call) -> Unit = {},
        onCallFinished: (Call) -> Unit = {},
    ): Int {
        require(offset >= 0L) { "offset negativo no permitido." }
        require(requestedSize >= 0 && requestedSize <= destination.size) { "Tamaño de lectura no válido." }
        if (requestedSize == 0) return 0
        val stream = openRangeStream(
            endpoint = endpoint,
            relativePath = relativePath,
            offset = offset,
            maxLength = requestedSize.toLong(),
            expectedTotalSize = expectedTotalSize,
            onCallCreated = onCallCreated,
            onCallFinished = onCallFinished,
        ) ?: return 0
        return stream.use { it.readUpTo(destination, 0, requestedSize) }
    }

    /**
     * Explicit probe verifying whether an endpoint honors HTTP `Range` + `Content-Range` with `206`.
     */
    fun probeRangeSupport(
        endpoint: SafServerEndpoint,
        relativePath: String,
        onCallCreated: (Call) -> Unit = {},
        onCallFinished: (Call) -> Unit = {},
    ): RangeProbeReport {
        val normalized = SafDocumentId.normalizeAndValidatePath(relativePath)
        val url = buildItemUrl(endpoint.baseHttpUrl, normalized, trailingSlash = false)
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-0")
        endpoint.authHeaderValue?.let { reqBuilder.header("Authorization", it) }
        val call = metadataClient.newCall(reqBuilder.build())
        onCallCreated(call)
        try {
            val resp = try {
                call.execute()
            } catch (e: UnknownServiceException) {
                throw wrapCleartextIfBlocked(endpoint, e)
            }
            resp.use {
                val rangeHeader = parseContentRange(it.header("Content-Range"))
                val bodyBytes = if (it.code == 206) {
                    it.body?.byteStream()?.use { stream ->
                        val buf = ByteArray(1)
                        stream.read(buf).coerceAtLeast(0)
                    } ?: 0
                } else {
                    if (it.code == 200) call.cancel()
                    0
                }
                return RangeProbeReport(
                    acceptsRanges = it.code == 206 && rangeHeader != null && (rangeHeader.start == 0L),
                    statusCode = it.code,
                    contentRange = rangeHeader,
                    bytesReturned = bodyBytes,
                )
            }
        } finally {
            onCallFinished(call)
        }
    }

    private fun handleRangeNotSatisfiable(resp: Response, offset: Long): Int {
        val cr = resp.header("Content-Range")?.trim().orEmpty()
        val matcher = UNSATISFIABLE_RANGE_PATTERN.matcher(cr)
        if (matcher.matches()) {
            val total = matcher.group(1)?.toLongOrNull()
            if (total != null && offset >= total) {
                return 0 // Standard EOF (also handles 0-byte empty files)
            }
        }
        throw SafProviderException("Rango HTTP no satisfiable (HTTP 416, Content-Range='$cr').")
    }

    // ---- WebDAV (RFC 4918 PROPFIND) ----

    private fun listWebDavChildren(
        endpoint: SafServerEndpoint,
        normalizedDir: String,
        onCallCreated: (Call) -> Unit,
        onCallFinished: (Call) -> Unit,
    ): List<SafRemoteEntry> {
        val url = buildItemUrl(endpoint.baseHttpUrl, normalizedDir, trailingSlash = true)
        val xml = executePropfind(endpoint, url, depth = "1", onCallCreated, onCallFinished)
        val parsed = parseWebDavMultiStatus(xml)
        val dirKey = normalizedDir.trim('/')
        return parsed.mapNotNull { entry ->
            val rel = entry.relativePath.trim('/')
            if (rel.isEmpty() || rel == dirKey) return@mapNotNull null
            entry.copy(relativePath = rel)
        }.sortedWith(compareByDescending<SafRemoteEntry> { it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    private fun statWebDav(
        endpoint: SafServerEndpoint,
        normalizedPath: String,
        onCallCreated: (Call) -> Unit,
        onCallFinished: (Call) -> Unit,
    ): SafRemoteEntry {
        val url = buildItemUrl(endpoint.baseHttpUrl, normalizedPath, trailingSlash = false)
        val xml = executePropfind(endpoint, url, depth = "0", onCallCreated, onCallFinished)
        val parsed = parseWebDavMultiStatus(xml)
        val match = parsed.firstOrNull { it.relativePath.trim('/') == normalizedPath }
            ?: parsed.firstOrNull()
            ?: throw FileNotFoundException("Elemento '$normalizedPath' no encontrado en WebDAV.")
        val safeName = SafDocumentId.displayNameOf(normalizedPath, match.name)
        return match.copy(
            name = safeName,
            relativePath = normalizedPath,
        )
    }

    private fun executePropfind(
        endpoint: SafServerEndpoint,
        url: HttpUrl,
        depth: String,
        onCallCreated: (Call) -> Unit,
        onCallFinished: (Call) -> Unit,
    ): String {
        val reqBuilder = Request.Builder()
            .url(url)
            .method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .header("Depth", depth)
            .header("Accept", "application/xml, text/xml")
        endpoint.authHeaderValue?.let { reqBuilder.header("Authorization", it) }

        val startedNs = System.nanoTime()
        val call = metadataClient.newCall(reqBuilder.build())
        onCallCreated(call)
        try {
            val resp = try {
                call.execute()
            } catch (e: UnknownServiceException) {
                throw wrapCleartextIfBlocked(endpoint, e)
            }
            resp.use {
                val latencyMs = elapsedMs(startedNs)
                diagnostics(
                    SafDiagnosticEvent(
                        operation = "PROPFIND_d$depth",
                        protocol = endpoint.protocol.rcloneType,
                        statusCode = it.code,
                        latencyMs = latencyMs,
                    ),
                )
                return when (it.code) {
                    207, 200 -> it.body?.string().orEmpty()
                    401, 403 -> throw SafAuthException("Autenticación WebDAV rechazada (HTTP ${it.code}).")
                    404 -> throw FileNotFoundException("Ruta WebDAV no encontrada: ${url.encodedPath}")
                    else -> throw SafProviderException("Error WebDAV PROPFIND HTTP ${it.code}.")
                }
            }
        } finally {
            onCallFinished(call)
        }
    }

    // ---- HTTP (rclone serve http HTML index + HEAD) ----

    private fun listHttpChildren(
        endpoint: SafServerEndpoint,
        normalizedDir: String,
        onCallCreated: (Call) -> Unit,
        onCallFinished: (Call) -> Unit,
    ): List<SafRemoteEntry> {
        val url = buildItemUrl(endpoint.baseHttpUrl, normalizedDir, trailingSlash = true)
        val reqBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "text/html, */*;q=0.1")
        endpoint.authHeaderValue?.let { reqBuilder.header("Authorization", it) }

        val startedNs = System.nanoTime()
        val call = metadataClient.newCall(reqBuilder.build())
        onCallCreated(call)
        val html = try {
            val resp = try {
                call.execute()
            } catch (e: UnknownServiceException) {
                throw wrapCleartextIfBlocked(endpoint, e)
            }
            resp.use {
                diagnostics(
                    SafDiagnosticEvent(
                        operation = "HTTP_LIST",
                        protocol = endpoint.protocol.rcloneType,
                        statusCode = it.code,
                        latencyMs = elapsedMs(startedNs),
                    ),
                )
                when (it.code) {
                    200 -> {
                        val ct = it.header("Content-Type").orEmpty()
                        if (!ct.contains("html", ignoreCase = true) && ct.isNotBlank()) {
                            throw SafProviderException("La ruta no es un directorio HTTP navegable.")
                        }
                        it.body?.string().orEmpty()
                    }
                    401, 403 -> throw SafAuthException("Autenticación HTTP rechazada (HTTP ${it.code}).")
                    404 -> throw FileNotFoundException("Directorio HTTP no encontrado: ${url.encodedPath}")
                    else -> throw SafProviderException("Error HTTP ${it.code} al listar directorio.")
                }
            }
        } finally {
            onCallFinished(call)
        }
        return parseHttpDirectoryListing(html, normalizedDir)
            .sortedWith(compareByDescending<SafRemoteEntry> { it.isDir }.thenBy { it.name.lowercase(Locale.ROOT) })
    }

    private fun statHttp(
        endpoint: SafServerEndpoint,
        normalizedPath: String,
        onCallCreated: (Call) -> Unit,
        onCallFinished: (Call) -> Unit,
    ): SafRemoteEntry {
        val fileUrl = buildItemUrl(endpoint.baseHttpUrl, normalizedPath, trailingSlash = false)
        val reqBuilder = Request.Builder().url(fileUrl).head()
        endpoint.authHeaderValue?.let { reqBuilder.header("Authorization", it) }

        val startedNs = System.nanoTime()
        val call = metadataClient.newCall(reqBuilder.build())
        onCallCreated(call)
        try {
            val resp = try {
                call.execute()
            } catch (e: UnknownServiceException) {
                throw wrapCleartextIfBlocked(endpoint, e)
            }
            resp.use {
                val contentLength = it.header("Content-Length")?.toLongOrNull() ?: -1L
                diagnostics(
                    SafDiagnosticEvent(
                        operation = "HTTP_HEAD",
                        protocol = endpoint.protocol.rcloneType,
                        statusCode = it.code,
                        contentLength = contentLength,
                        latencyMs = elapsedMs(startedNs),
                    ),
                )
                when (it.code) {
                    200 -> {
                        val ct = it.header("Content-Type").orEmpty()
                        val name = SafDocumentId.displayNameOf(normalizedPath, normalizedPath)
                        val ext = RemoteFileOpener.extractExtension(name)
                        val isHtmlFileExt = ext == "html" || ext == "htm" || ext == "xhtml"
                        val isDirByHeader = ct.contains("text/html", ignoreCase = true) &&
                            it.header("Accept-Ranges") == null &&
                            !isHtmlFileExt
                        if (isDirByHeader) {
                            return SafRemoteEntry(
                                name = name,
                                relativePath = normalizedPath,
                                isDir = true,
                                sizeBytes = -1L,
                                lastModifiedMs = -1L,
                                mimeType = MIME_TYPE_DIR,
                            )
                        }
                        val modMs = parseHttpDate(it.header("Last-Modified"))
                        val mime = RemoteFileOpener.detectMimeType(name, ct)
                        return SafRemoteEntry(
                            name = name,
                            relativePath = normalizedPath,
                            isDir = false,
                            sizeBytes = contentLength,
                            lastModifiedMs = modMs,
                            mimeType = mime,
                        )
                    }
                    301, 302, 303, 307, 308 -> {
                        val loc = it.header("Location").orEmpty()
                        if (loc.endsWith('/')) {
                            val name = SafDocumentId.displayNameOf(normalizedPath, normalizedPath)
                            return SafRemoteEntry(
                                name = name,
                                relativePath = normalizedPath,
                                isDir = true,
                                sizeBytes = -1L,
                                lastModifiedMs = -1L,
                                mimeType = MIME_TYPE_DIR,
                            )
                        }
                        throw FileNotFoundException("Redirección inesperada para '$normalizedPath'.")
                    }
                    401, 403 -> throw SafAuthException("Autenticación HTTP rechazada (HTTP ${it.code}).")
                    404 -> throw FileNotFoundException("Elemento '$normalizedPath' no encontrado en servidor HTTP.")
                    else -> throw SafProviderException("Error HTTP ${it.code} al consultar '$normalizedPath'.")
                }
            }
        } finally {
            onCallFinished(call)
        }
    }

    private fun wrapCleartextIfBlocked(endpoint: SafServerEndpoint, cause: UnknownServiceException): SafProviderException {
        val host = endpoint.baseHttpUrl.host
        return if (host != "127.0.0.1" && host != "localhost" && host != "::1") {
            SafProviderException(
                "Android bloqueó el acceso HTTP interno a '$host'. Configura el servidor en 0.0.0.0 (LAN + SAF) o 127.0.0.1 (solo SAF) para permitir acceso por loopback seguro.",
                cause,
            )
        } else {
            SafProviderException(cause.message ?: "No se pudo conectar por HTTP al servidor local.", cause)
        }
    }

    companion object {
        const val MIME_TYPE_DIR = "vnd.android.document/directory"

        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <D:propfind xmlns:D="DAV:">
              <D:prop>
                <D:displayname/>
                <D:resourcetype/>
                <D:getcontentlength/>
                <D:getlastmodified/>
                <D:getcontenttype/>
              </D:prop>
            </D:propfind>
        """.trimIndent()

        private val CONTENT_RANGE_PATTERN = Pattern.compile(
            "^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$",
            Pattern.CASE_INSENSITIVE,
        )
        private val UNSATISFIABLE_RANGE_PATTERN = Pattern.compile(
            "^bytes\\s+\\*/(\\d+)$",
            Pattern.CASE_INSENSITIVE,
        )
        private val HTML_ANCHOR_PATTERN = Pattern.compile(
            "<a\\b[^>]*href\\s*=\\s*\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>|<a\\b[^>]*href\\s*=\\s*'([^']+)'[^>]*>([\\s\\S]*?)</a>",
            Pattern.CASE_INSENSITIVE,
        )
        private val HTML_TAG_PATTERN = Pattern.compile("<[^>]+>")
        private val DATA_SIZE_ATTR_PATTERN = Pattern.compile(
            "(?:data-bytes|data-size)\\s*=\\s*\"(\\d+)\"|(?:data-bytes|data-size)\\s*=\\s*'(\\d+)'",
            Pattern.CASE_INSENSITIVE,
        )

        private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000L

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        fun defaultMetadataOkHttpClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        /**
         * Resolves the local loopback URL for KiwaSync's own running `rclone serve` instance.
         * Never opens additional LAN access or embeds passwords in the URL.
         */
        fun resolveLoopbackEndpoint(
            config: LocalServerConfig,
            boundAddress: String,
            passwordChars: CharArray?,
        ): SafServerEndpoint {
            try {
                val (host, port) = parseBoundHostAndPort(boundAddress, config.port)
                val connectHost = when (host) {
                    "0.0.0.0", "" -> "127.0.0.1"
                    "::" -> "[::1]"
                    else -> if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
                }
                val baseUrl = "${config.protocol.urlScheme}://$connectHost:$port/".toHttpUrl()
                val authHeader = if (config.authEnabled && config.authUsername.isNotBlank()) {
                    val pass = passwordChars ?: throw SafAuthException(
                        "El servidor '${config.name}' requiere contraseña pero no está disponible.",
                    )
                    buildBasicAuthHeader(config.authUsername.trim(), pass)
                } else {
                    null
                }
                return SafServerEndpoint(
                    baseHttpUrl = baseUrl,
                    protocol = config.protocol,
                    authHeaderValue = authHeader,
                )
            } finally {
                passwordChars?.fill('\u0000')
            }
        }

        private fun buildBasicAuthHeader(username: String, password: CharArray): String {
            val userBytes = username.toByteArray(StandardCharsets.UTF_8)
            val passBytes = String(password).toByteArray(StandardCharsets.UTF_8)
            val combined = ByteArray(userBytes.size + 1 + passBytes.size)
            return try {
                System.arraycopy(userBytes, 0, combined, 0, userBytes.size)
                combined[userBytes.size] = ':'.code.toByte()
                System.arraycopy(passBytes, 0, combined, userBytes.size + 1, passBytes.size)
                "Basic " + Base64.getEncoder().encodeToString(combined)
            } finally {
                passBytes.fill(0)
                combined.fill(0)
            }
        }

        fun parseBoundHostAndPort(boundAddress: String, fallbackPort: Int): Pair<String, Int> {
            val clean = boundAddress.trim()
            if (clean.isEmpty()) return "127.0.0.1" to fallbackPort
            if (clean.startsWith('[')) {
                val close = clean.indexOf(']')
                if (close > 1) {
                    val host = clean.substring(1, close)
                    val port = clean.substring(close + 1).removePrefix(":").toIntOrNull() ?: fallbackPort
                    return host to port
                }
            }
            val colon = clean.lastIndexOf(':')
            if (colon > 0) {
                val host = clean.substring(0, colon)
                val port = clean.substring(colon + 1).toIntOrNull() ?: fallbackPort
                return host to port
            }
            return clean to fallbackPort
        }

        fun buildItemUrl(baseUrl: HttpUrl, normalizedRelativePath: String, trailingSlash: Boolean): HttpUrl {
            val builder = baseUrl.newBuilder().encodedPath("/")
            if (normalizedRelativePath.isNotEmpty()) {
                for (segment in normalizedRelativePath.split('/')) {
                    builder.addPathSegment(segment)
                }
            }
            if (trailingSlash) {
                builder.addPathSegment("")
            }
            return builder.build()
        }

        fun parseContentRange(header: String?): ContentRangeHeader? {
            val raw = header?.trim() ?: return null
            val m = CONTENT_RANGE_PATTERN.matcher(raw)
            if (!m.matches()) return null
            val start = m.group(1)?.toLongOrNull() ?: return null
            val end = m.group(2)?.toLongOrNull() ?: return null
            val totalStr = m.group(3)
            val total = if (totalStr == "*") null else totalStr?.toLongOrNull()
            return ContentRangeHeader(start = start, endInclusive = end, totalLength = total)
        }

        fun parseHttpDate(value: String?): Long {
            val raw = value?.trim().orEmpty()
            if (raw.isEmpty()) return -1L
            return runCatching {
                ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            }.getOrDefault(-1L)
        }

        /**
         * RFC 3986 UTF-8 percent decoder for URL path segments.
         * Unlike `URLDecoder.decode`, preserves literal `+` characters verbatim.
         */
        fun percentDecodePath(encoded: String): String {
            if (!encoded.contains('%')) return encoded
            val bytes = encoded.toByteArray(StandardCharsets.US_ASCII)
            val out = java.io.ByteArrayOutputStream(bytes.size)
            var i = 0
            while (i < bytes.size) {
                val b = bytes[i]
                if (b == '%'.code.toByte() && i + 2 < bytes.size) {
                    val hi = hexDigit(bytes[i + 1])
                    val lo = hexDigit(bytes[i + 2])
                    if (hi >= 0 && lo >= 0) {
                        out.write((hi shl 4) or lo)
                        i += 3
                        continue
                    }
                }
                out.write(b.toInt())
                i++
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }

        private fun hexDigit(byte: Byte): Int = when (val c = byte.toInt().toChar()) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        fun parseWebDavMultiStatus(xml: String): List<SafRemoteEntry> {
            val factory = XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = true
            }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(xml))

            val results = mutableListOf<SafRemoteEntry>()
            var inResponse = false
            var inResourceType = false
            var currentTag: String? = null

            var href = ""
            var displayName = ""
            var isCollection = false
            var sizeBytes = -1L
            var modMs = -1L
            var contentType = ""

            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val name = parser.name?.lowercase(Locale.ROOT).orEmpty()
                        currentTag = name
                        when (name) {
                            "response" -> {
                                inResponse = true
                                inResourceType = false
                                href = ""
                                displayName = ""
                                isCollection = false
                                sizeBytes = -1L
                                modMs = -1L
                                contentType = ""
                            }
                            "resourcetype" -> if (inResponse) inResourceType = true
                            "collection" -> if (inResponse && inResourceType) isCollection = true
                        }
                    }
                    XmlPullParser.TEXT -> {
                        if (inResponse) {
                            val text = parser.text.orEmpty()
                            when (currentTag) {
                                "href" -> href += text
                                "displayname" -> displayName += text
                                "getcontentlength" -> {
                                    val trimmed = text.trim()
                                    if (trimmed.isNotEmpty()) {
                                        sizeBytes = trimmed.toLongOrNull() ?: sizeBytes
                                    }
                                }
                                "getlastmodified" -> {
                                    val parsed = parseHttpDate(text)
                                    if (parsed >= 0L) modMs = parsed
                                }
                                "getcontenttype" -> contentType += text
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val name = parser.name?.lowercase(Locale.ROOT).orEmpty()
                        if (name == "resourcetype") inResourceType = false
                        if (name == "response" && inResponse) {
                            inResponse = false
                            val rawPath = extractPathFromHref(href.trim())
                            val decodedPath = percentDecodePath(rawPath).trim('/')
                            val isDir = isCollection || rawPath.endsWith('/')
                            val safeRel = if (decodedPath.isEmpty()) {
                                ""
                            } else {
                                runCatching { SafDocumentId.normalizeAndValidatePath(decodedPath) }.getOrNull()
                            }
                            if (safeRel != null) {
                                val resolvedName = displayName.trim().takeIf { it.isNotEmpty() && !it.contains('/') }
                                    ?: safeRel.substringAfterLast('/')
                                val mime = if (isDir) {
                                    MIME_TYPE_DIR
                                } else {
                                    RemoteFileOpener.detectMimeType(resolvedName, contentType.trim())
                                }
                                results.add(
                                    SafRemoteEntry(
                                        name = resolvedName,
                                        relativePath = safeRel,
                                        isDir = isDir,
                                        sizeBytes = if (isDir) -1L else sizeBytes,
                                        lastModifiedMs = modMs,
                                        mimeType = mime,
                                    ),
                                )
                            }
                        }
                        currentTag = null
                    }
                }
                eventType = parser.next()
            }
            return results
        }

        private fun extractPathFromHref(href: String): String {
            if (href.isEmpty()) return ""
            return if (href.startsWith("http://", ignoreCase = true) || href.startsWith("https://", ignoreCase = true)) {
                runCatching { URI(href).rawPath.orEmpty() }.getOrDefault("")
            } else {
                href.substringBefore('?').substringBefore('#')
            }
        }

        fun parseHttpDirectoryListing(html: String, currentDirPath: String): List<SafRemoteEntry> {
            val entriesByPath = linkedMapOf<String, SafRemoteEntry>()
            val matcher = HTML_ANCHOR_PATTERN.matcher(html)
            while (matcher.find()) {
                val rawHref = (matcher.group(1) ?: matcher.group(3)).orEmpty().trim()
                val rawLabel = (matcher.group(2) ?: matcher.group(4)).orEmpty()
                if (rawHref.isEmpty()) continue
                if (rawHref.startsWith("?") || rawHref.startsWith("#")) continue
                if (rawHref.startsWith("http://", ignoreCase = true) || rawHref.startsWith("https://", ignoreCase = true)) continue
                if (rawHref.startsWith("javascript:", ignoreCase = true) || rawHref.startsWith("mailto:", ignoreCase = true)) continue

                val cleanHref = rawHref.substringBefore('?').substringBefore('#')
                if (cleanHref == "." || cleanHref == "./" || cleanHref == ".." || cleanHref == "../" || cleanHref == "/") {
                    continue
                }
                val isDir = cleanHref.endsWith('/')
                val relativeHref = if (cleanHref.startsWith('/')) {
                    val decodedAbs = percentDecodePath(cleanHref).trim('/')
                    val base = currentDirPath.trim('/')
                    if (base.isEmpty()) {
                        decodedAbs
                    } else {
                        if (decodedAbs == base || !decodedAbs.startsWith("$base/")) continue
                        decodedAbs.removePrefix("$base/")
                    }
                } else {
                    percentDecodePath(cleanHref).trim('/')
                }

                if (relativeHref.isEmpty() || relativeHref == "." || relativeHref == "..") continue
                if (relativeHref.contains('/') || relativeHref.contains('\\')) continue

                val fullRelPath = runCatching {
                    SafDocumentId.joinPath(currentDirPath, relativeHref)
                }.getOrNull() ?: continue

                val cleanLabel = unescapeHtmlBasic(HTML_TAG_PATTERN.matcher(rawLabel).replaceAll(""))
                    .trim()
                    .removeSuffix("/")
                val displayName = cleanLabel.takeIf { it.isNotEmpty() && it != relativeHref && !it.contains('/') && it != "Parent Directory" }
                    ?: relativeHref
                if (displayName == "Parent Directory") continue

                // Only accept exact integer byte counts if exposed via data-size/data-bytes attributes.
                // Never guess approximate byte counts from human-readable text like "612.4 MiB".
                val exactSize = if (isDir) {
                    -1L
                } else {
                    val snippetEnd = (matcher.end() + 256).coerceAtMost(html.length)
                    val attrMatcher = DATA_SIZE_ATTR_PATTERN.matcher(html.substring(matcher.start(), snippetEnd))
                    if (attrMatcher.find()) {
                        (attrMatcher.group(1) ?: attrMatcher.group(2))?.toLongOrNull() ?: -1L
                    } else {
                        -1L
                    }
                }

                val mime = if (isDir) {
                    MIME_TYPE_DIR
                } else {
                    RemoteFileOpener.detectMimeType(relativeHref, null)
                }

                entriesByPath.putIfAbsent(
                    fullRelPath,
                    SafRemoteEntry(
                        name = relativeHref.ifBlank { displayName },
                        relativePath = fullRelPath,
                        isDir = isDir,
                        sizeBytes = exactSize,
                        lastModifiedMs = -1L,
                        mimeType = mime,
                    ),
                )
            }
            return entriesByPath.values.toList()
        }

        private fun unescapeHtmlBasic(input: String): String = input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#x27;", "'")
    }
}
