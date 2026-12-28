package com.example.provider

import com.example.core.serve.LocalServerConfig
import com.example.core.serve.LocalServerManager
import com.example.core.serve.LocalServerRepository
import com.example.core.serve.LocalServerRuntimeInfo
import com.example.core.serve.LocalServerState
import com.example.core.serve.ServerProtocol
import java.io.FileNotFoundException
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
 */
class KiwaSafBackend(
    private val serverRepository: LocalServerRepository,
    private val serverManager: LocalServerManager,
    private val httpClient: SafHttpRangeClient = SafHttpRangeClient(),
) {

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
            ?: throw FileNotFoundException("El servidor ya no existe o fue eliminado permanentemente.")
        if (!isSafCompatibleProtocol(cfg.protocol)) {
            throw FileNotFoundException("El servidor '${cfg.name}' (${cfg.protocol.displayName}) no se publica como sistema de archivos en SAF.")
        }
        val rt = serverManager.runtimeStates.value[cfg.id]
        if (rt == null || rt.state != LocalServerState.RUNNING || rt.boundAddress.isNullOrBlank()) {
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
        val endpoint = resolveEndpoint(active)
        val entry = httpClient.stat(endpoint, parsed.relativePath, rootTitle)
        return entry.toDocumentMeta(parsed.serverKey)
    }

    fun queryChildDocuments(parentDocumentId: String): List<SafDocumentMeta> {
        val parsed = parseDocumentIdOrThrow(parentDocumentId)
        val active = resolveActiveServer(parsed.serverKey)
        val endpoint = resolveEndpoint(active)
        val children = httpClient.listChildren(endpoint, parsed.relativePath)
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
        val meta = httpClient.stat(endpoint, parsed.relativePath, rootTitle)
        if (meta.isDir) {
            throw FileNotFoundException("No se puede abrir una carpeta como archivo.")
        }
        return RemoteRangeProxyCallback(
            endpoint = endpoint,
            relativePath = parsed.relativePath,
            rootDisplayName = rootTitle,
            httpClient = httpClient,
            initialKnownSize = meta.sizeBytes,
        )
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
        fun isSafCompatibleProtocol(protocol: ServerProtocol): Boolean =
            protocol == ServerProtocol.HTTP || protocol == ServerProtocol.WEBDAV
    }
}
