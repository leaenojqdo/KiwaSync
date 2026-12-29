package com.example.provider

import com.example.core.serve.LocalServerConfig
import com.example.core.serve.LocalServerManager
import com.example.core.serve.LocalServerRepository
import com.example.core.serve.LocalServerRuntimeInfo
import com.example.core.serve.LocalServerState
import com.example.core.serve.ServerProtocol
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.runBlocking

data class SafRootInfo(
    val rootId: String,
    val serverKey: String,
    val rootDocumentId: String,
    val title: String,
    val summary: String,
    val protocol: ServerProtocol,
)

data class SafDocumentMeta(
    val documentId: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long, // -1 if unknown or directory
    val lastModifiedMs: Long, // -1 if unknown
    val isDir: Boolean,
)

data class ActiveSafServer(
    val config: LocalServerConfig,
    val runtime: LocalServerRuntimeInfo,
    val serverKey: String,
)

/**
 * Coordinates KiwaSync's existing [LocalServerManager] and [LocalServerRepository]
 * with [SafHttpRangeClient] so [KiwaDocumentsProvider] reuses active HTTP/WebDAV
 * servers directly without duplicating the rclone engine or creating extra services.
 *
 * Includes a short-TTL (15 s), bounded, positive-only file metadata cache so that
 * `queryDocument()` followed immediately by `openDocument()` reuses the exact file
 * size without a redundant `HEAD`/`PROPFIND` round-trip. Errors, unknown (`-1`) sizes,
 * and empty directory listings are NEVER cached.
 */
data class KiwaFishRemoteServer(
    val id: String,
    val name: String,
    val protocol: String,
    val active: Boolean,
    val baseUrl: String?,
    val authorization: String?,
)

class KiwaSafBackend(
    private val serverRepository: LocalServerRepository,
    private val serverManager: LocalServerManager,
    private val httpClient: SafHttpRangeClient = SafHttpRangeClient(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val diagnostics: (SafDiagnosticEvent) -> Unit = {},
) {
    private val metadataCacheLock = Any()
    private val fileMetaCache = object : LinkedHashMap<String, CachedEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedEntry>?): Boolean =
            size > MAX_META_CACHE_ENTRIES
    }

    private data class CachedEntry(
        val entry: SafRemoteEntry,
        val expiresAtMs: Long,
        val startedAtMs: Long?,
    )

    fun invalidateCacheForServer(serverKey: String? = null) {
        synchronized(metadataCacheLock) {
            if (serverKey == null) {
                fileMetaCache.clear()
            } else {
                val prefix = "$serverKey|"
                fileMetaCache.keys.removeAll { it.startsWith(prefix) }
            }
        }
    }

    fun listActiveRoots(): List<SafRootInfo> {
        val runtimes = serverManager.runtimeStates.value
        val allServers = runBlocking { serverRepository.getAllServers() }
        return allServers.mapNotNull { cfg ->
            if (!isSafCompatibleProtocol(cfg.protocol)) return@mapNotNull null
            val rt = runtimes[cfg.id] ?: return@mapNotNull null
            if (rt.state != LocalServerState.RUNNING || rt.boundAddress.isNullOrBlank()) return@mapNotNull null
            val key = SafDocumentId.serverKeyFor(cfg)
            SafRootInfo(
                rootId = key,
                serverKey = key,
                rootDocumentId = SafDocumentId.encodeRoot(key),
                title = SafDocumentId.rootDisplayTitle(cfg),
                summary = cfg.targetDisplaySummary(),
                protocol = cfg.protocol,
            )
        }
    }

    fun resolveActiveServer(serverKey: String): ActiveSafServer {
        val allServers = runBlocking { serverRepository.getAllServers() }
        val cfg = allServers.firstOrNull { SafDocumentId.serverKeyFor(it) == serverKey }
            ?: run {
                invalidateCacheForServer(serverKey)
                throw FileNotFoundException("El servidor ya no existe o fue eliminado permanentemente.")
            }
        if (!isSafCompatibleProtocol(cfg.protocol)) {
            throw FileNotFoundException("El servidor '${cfg.name}' (${cfg.protocol.displayName}) no se publica como sistema de archivos en SAF.")
        }
        val rt = serverManager.runtimeStates.value[cfg.id]
        if (rt == null || rt.state != LocalServerState.RUNNING || rt.boundAddress.isNullOrBlank()) {
            invalidateCacheForServer(serverKey)
            throw FileNotFoundException("El servidor '${cfg.name}' está detenido. Inícialo en KiwaSync → Red para acceder.")
        }
        return ActiveSafServer(config = cfg, runtime = rt, serverKey = serverKey)
    }

    fun resolveEndpoint(active: ActiveSafServer): SafServerEndpoint {
        val passwordChars = if (active.config.authEnabled) {
            runBlocking { serverRepository.unsealPassword(active.config.id) }
                .getOrElse { err ->
                    throw SafAuthException("No se pudieron leer las credenciales seguras del servidor: ${err.message ?: "error Keystore"}")
                }
        } else {
            null
        }
        return SafHttpRangeClient.resolveLoopbackEndpoint(
            config = active.config,
            boundAddress = active.runtime.boundAddress.orEmpty(),
            passwordChars = passwordChars,
        )
    }

    /** Lists configured HTTP/WebDAV servers, including stopped entries so Jellyfin can
     * distinguish a temporarily unavailable root from a deleted one. */
    fun listKiwaFishRemoteServers(): List<KiwaFishRemoteServer> {
        val configs = runBlocking { serverRepository.getAllServers() }
        val runtimes = serverManager.runtimeStates.value
        return configs.mapNotNull { config ->
            if (!isSafCompatibleProtocol(config.protocol)) return@mapNotNull null
            val key = SafDocumentId.serverKeyFor(config)
            val runtime = runtimes[config.id]
            val active = runtime != null &&
                runtime.state == LocalServerState.RUNNING &&
                !runtime.boundAddress.isNullOrBlank() &&
                runCatching {
                    val host = SafHttpRangeClient.parseBoundHostAndPort(runtime.boundAddress!!, config.port).first
                    host in setOf("", "0.0.0.0", "::", "127.0.0.1", "::1")
                }.getOrDefault(false)
            KiwaFishRemoteServer(
                id = key,
                name = SafDocumentId.rootDisplayTitle(config),
                protocol = config.protocol.rcloneType,
                active = active,
                baseUrl = null,
                authorization = null,
            )
        }
    }

    /** Returns one active server's loopback endpoint only when KiwaFish opens its media. */
    fun resolveKiwaFishEndpoint(serverKey: String): KiwaFishRemoteServer {
        val active = resolveRemoteActiveServer(serverKey)
        val endpoint = resolveEndpoint(active)
        val host = endpoint.baseHttpUrl.host
        if (host != "127.0.0.1" && host != "::1") {
            throw IOException("El endpoint rclone no está limitado a loopback.")
        }
        return KiwaFishRemoteServer(
            id = serverKey,
            name = SafDocumentId.rootDisplayTitle(active.config),
            protocol = active.config.protocol.rcloneType,
            active = true,
            baseUrl = endpoint.baseHttpUrl.toString(),
            authorization = endpoint.authHeaderValue,
        )
    }

    private fun resolveRemoteActiveServer(serverKey: String): ActiveSafServer {
        val configs = runBlocking { serverRepository.getAllServers() }
        val config = configs.firstOrNull { SafDocumentId.serverKeyFor(it) == serverKey }
            ?: throw FileNotFoundException("El servidor remoto ya no existe en KiwaSync.")
        if (!isSafCompatibleProtocol(config.protocol)) {
            throw FileNotFoundException("El servidor remoto ya no ofrece HTTP/WebDAV.")
        }
        val runtime = serverManager.runtimeStates.value[config.id]
        if (runtime == null || runtime.state != LocalServerState.RUNNING || runtime.boundAddress.isNullOrBlank()) {
            throw IOException("El servidor remoto está detenido o no disponible en KiwaSync.")
        }
        return ActiveSafServer(config, runtime, serverKey)
    }

    /** Read-only metadata API for the authenticated KiwaFish IPC bridge. */
    fun listRemoteChildren(serverKey: String, relativePath: String): List<SafRemoteEntry> {
        val active = resolveRemoteActiveServer(serverKey)
        val normalized = SafDocumentId.normalizeAndValidatePath(relativePath)
        return httpClient.listChildren(resolveEndpoint(active), normalized)
    }

    /** Read-only metadata API for the authenticated KiwaFish IPC bridge. */
    fun statRemoteEntry(serverKey: String, relativePath: String): SafRemoteEntry {
        val active = resolveRemoteActiveServer(serverKey)
        val normalized = SafDocumentId.normalizeAndValidatePath(relativePath)
        return httpClient.stat(
            endpoint = resolveEndpoint(active),
            relativePath = normalized,
            rootDisplayName = SafDocumentId.rootDisplayTitle(active.config),
        )
    }

    fun queryDocument(documentId: String): SafDocumentMeta {
        val parsed = parseDocumentIdOrThrow(documentId)
        val active = resolveActiveServer(parsed.serverKey)
        val rootTitle = SafDocumentId.rootDisplayTitle(active.config)
        if (parsed.isRoot) {
            return SafDocumentMeta(
                documentId = SafDocumentId.encodeRoot(parsed.serverKey),
                displayName = rootTitle,
                mimeType = SafHttpRangeClient.MIME_TYPE_DIR,
                sizeBytes = -1L,
                lastModifiedMs = active.runtime.startedAtMs ?: -1L,
                isDir = true,
            )
        }
        getCachedFileMeta(parsed.serverKey, parsed.relativePath, active.runtime.startedAtMs)?.let { cached ->
            return cached.toDocumentMeta(parsed.serverKey)
        }
        val endpoint = resolveEndpoint(active)
        val entry = httpClient.stat(endpoint, parsed.relativePath, rootTitle)
        putCachedFileMeta(parsed.serverKey, parsed.relativePath, entry, active.runtime.startedAtMs)
        return entry.toDocumentMeta(parsed.serverKey)
    }

    fun queryChildDocuments(parentDocumentId: String): List<SafDocumentMeta> {
        val parsed = parseDocumentIdOrThrow(parentDocumentId)
        val active = resolveActiveServer(parsed.serverKey)
        val endpoint = resolveEndpoint(active)
        val children = httpClient.listChildren(endpoint, parsed.relativePath)
        // Warm positive-only file metadata cache for entries that already expose exact size
        for (child in children) {
            putCachedFileMeta(parsed.serverKey, child.relativePath, child, active.runtime.startedAtMs)
        }
        return children.map { it.toDocumentMeta(parsed.serverKey) }
    }

    fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = runCatching { SafDocumentId.decode(parentDocumentId) }.getOrNull() ?: return false
        val child = runCatching { SafDocumentId.decode(documentId) }.getOrNull() ?: return false
        if (parent.serverKey != child.serverKey) return false
        return SafDocumentId.isChildOrSamePath(parent.relativePath, child.relativePath)
    }

    fun openProxyCallback(documentId: String): RemoteRangeProxyCallback {
        val parsed = parseDocumentIdOrThrow(documentId)
        if (parsed.isRoot) {
            throw FileNotFoundException("No se puede abrir la raíz de un servidor como archivo.")
        }
        val active = resolveActiveServer(parsed.serverKey)
        val endpoint = resolveEndpoint(active)
        val rootTitle = SafDocumentId.rootDisplayTitle(active.config)
        val meta = getCachedFileMeta(parsed.serverKey, parsed.relativePath, active.runtime.startedAtMs)
            ?: httpClient.stat(endpoint, parsed.relativePath, rootTitle).also { fresh ->
                putCachedFileMeta(parsed.serverKey, parsed.relativePath, fresh, active.runtime.startedAtMs)
            }
        if (meta.isDir) {
            throw FileNotFoundException("No se puede abrir una carpeta como archivo.")
        }
        return RemoteRangeProxyCallback(
            endpoint = endpoint,
            relativePath = parsed.relativePath,
            rootDisplayName = rootTitle,
            httpClient = httpClient,
            initialKnownSize = meta.sizeBytes,
            useOpenEndedStreaming = true,
            diagnostics = diagnostics,
        )
    }

    private fun cacheKey(serverKey: String, relativePath: String): String = "$serverKey|$relativePath"

    private fun getCachedFileMeta(serverKey: String, relativePath: String, startedAtMs: Long?): SafRemoteEntry? {
        val key = cacheKey(serverKey, relativePath)
        val now = clockMs()
        synchronized(metadataCacheLock) {
            val cached = fileMetaCache[key] ?: return null
            if (now >= cached.expiresAtMs || cached.startedAtMs != startedAtMs) {
                fileMetaCache.remove(key)
                return null
            }
            return cached.entry
        }
    }

    private fun putCachedFileMeta(serverKey: String, relativePath: String, entry: SafRemoteEntry, startedAtMs: Long?) {
        // Never cache directories, errors, empty listings, or unknown (-1) sizes!
        if (entry.isDir || entry.sizeBytes < 0L) return
        val key = cacheKey(serverKey, relativePath)
        val now = clockMs()
        synchronized(metadataCacheLock) {
            fileMetaCache[key] = CachedEntry(
                entry = entry,
                expiresAtMs = now + FILE_META_CACHE_TTL_MS,
                startedAtMs = startedAtMs,
            )
        }
    }

    private fun parseDocumentIdOrThrow(documentId: String): ParsedSafDocumentId =
        runCatching { SafDocumentId.decode(documentId) }.getOrElse { err ->
            throw FileNotFoundException(err.message ?: "Identificador de documento no válido.")
        }

    private fun SafRemoteEntry.toDocumentMeta(serverKey: String): SafDocumentMeta =
        SafDocumentMeta(
            documentId = SafDocumentId.encode(serverKey, relativePath),
            displayName = name,
            mimeType = mimeType,
            sizeBytes = if (isDir) -1L else sizeBytes,
            lastModifiedMs = lastModifiedMs,
            isDir = isDir,
        )

    companion object {
        private const val FILE_META_CACHE_TTL_MS = 15_000L
        private const val MAX_META_CACHE_ENTRIES = 256

        fun isSafCompatibleProtocol(protocol: ServerProtocol): Boolean =
            protocol == ServerProtocol.HTTP || protocol == ServerProtocol.WEBDAV
    }
}
