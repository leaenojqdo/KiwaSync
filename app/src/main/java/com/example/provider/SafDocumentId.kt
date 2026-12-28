package com.example.provider

import com.example.core.serve.LocalServerConfig
import java.util.Base64

data class ParsedSafDocumentId(
    val serverKey: String,
    val relativePath: String,
) {
    val isRoot: Boolean
        get() = relativePath.isEmpty()
}

/**
 * Credential-free, traversal-safe, reversible identifiers for [KiwaDocumentsProvider].
 *
 * Format:
 * - Root:  `r:<serverKey>`
 * - Child: `p:<serverKey>:<base64url-no-padding(UTF-8 normalizedRelativePath)>`
 *
 * `<serverKey>` uses the server's immutable UUID (`u_<uuid>`) generated on creation so that
 * stopping, restarting, editing, or renaming a server preserves the exact same `rootId` and
 * `documentId`, and permanently deleting a server can never cause another server to inherit
 * its stale SAF permissions.
 */
object SafDocumentId {

    private const val ROOT_PREFIX = "r"
    private const val PATH_PREFIX = "p"
    private val SERVER_KEY_REGEX = Regex("^[ui]_[a-z0-9-]+$")
    private val BASE64_ENCODER = Base64.getUrlEncoder().withoutPadding()
    private val BASE64_DECODER = Base64.getUrlDecoder()

    fun serverKeyFor(config: LocalServerConfig): String {
        val uuid = config.dlnaUuid.trim().lowercase()
        return if (uuid.isNotBlank() && SERVER_KEY_REGEX.matches("u_$uuid")) {
            "u_$uuid"
        } else {
            require(config.id > 0L) { "El servidor necesita un identificador persistido válido." }
            "i_${config.id}"
        }
    }

    fun rootIdFor(config: LocalServerConfig): String = serverKeyFor(config)

    fun rootDisplayTitle(config: LocalServerConfig): String {
        val name = config.name.trim().ifBlank { "Servidor" }
        return "${config.protocol.displayName} — $name"
    }

    fun encodeRoot(serverKey: String): String {
        validateServerKey(serverKey)
        return "$ROOT_PREFIX:$serverKey"
    }

    fun encode(serverKey: String, relativePath: String): String {
        validateServerKey(serverKey)
        val normalized = normalizeAndValidatePath(relativePath)
        if (normalized.isEmpty()) {
            return encodeRoot(serverKey)
        }
        val encoded = BASE64_ENCODER.encodeToString(normalized.toByteArray(Charsets.UTF_8))
        return "$PATH_PREFIX:$serverKey:$encoded"
    }

    fun decode(documentId: String): ParsedSafDocumentId {
        require(documentId.isNotBlank()) { "Identificador de documento vacío." }
        val parts = documentId.split(':')
        return when (parts.firstOrNull()) {
            ROOT_PREFIX -> {
                require(parts.size == 2) { "Identificador de raíz no válido." }
                val key = parts[1]
                validateServerKey(key)
                ParsedSafDocumentId(serverKey = key, relativePath = "")
            }
            PATH_PREFIX -> {
                require(parts.size == 3 && parts[2].isNotEmpty()) { "Identificador de documento no válido." }
                val key = parts[1]
                validateServerKey(key)
                val rawBytes = runCatching { BASE64_DECODER.decode(parts[2]) }.getOrElse {
                    throw IllegalArgumentException("Codificación de ruta no válida en documentId.")
                }
                val decoded = String(rawBytes, Charsets.UTF_8)
                val normalized = normalizeAndValidatePath(decoded)
                require(normalized.isNotEmpty()) { "Ruta de documento vacía." }
                ParsedSafDocumentId(serverKey = key, relativePath = normalized)
            }
            else -> throw IllegalArgumentException("Prefijo de documentId desconocido.")
        }
    }

    fun normalizeAndValidatePath(raw: String): String {
        require(!raw.contains('\u0000')) { "La ruta contiene caracteres nulos no permitidos." }
        require(!raw.contains('\\')) { "La ruta contiene separadores '\\' no permitidos." }
        val trimmed = raw.trim('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/')
        for (segment in segments) {
            require(segment.isNotEmpty()) { "La ruta contiene segmentos vacíos." }
            require(segment != "." && segment != "..") { "La ruta no puede contener '.' ni '..'." }
            require(segment.none { it.code < 0x20 || it.code == 0x7F }) {
                "La ruta contiene caracteres de control no permitidos."
            }
        }
        return segments.joinToString("/")
    }

    fun joinPath(parentRelativePath: String, childName: String): String {
        require(childName.isNotEmpty()) { "Nombre de elemento vacío." }
        require(!childName.contains('/') && !childName.contains('\\') && !childName.contains('\u0000')) {
            "Nombre de elemento no válido."
        }
        require(childName != "." && childName != "..") { "Nombre de elemento no válido." }
        val parent = normalizeAndValidatePath(parentRelativePath)
        return if (parent.isEmpty()) childName else "$parent/$childName"
    }

    fun isChildOrSamePath(parentRelativePath: String, candidateRelativePath: String): Boolean {
        val parent = runCatching { normalizeAndValidatePath(parentRelativePath) }.getOrNull() ?: return false
        val candidate = runCatching { normalizeAndValidatePath(candidateRelativePath) }.getOrNull() ?: return false
        if (parent.isEmpty()) return true
        return candidate == parent || candidate.startsWith("$parent/")
    }

    fun displayNameOf(relativePath: String, fallback: String): String {
        val normalized = runCatching { normalizeAndValidatePath(relativePath) }.getOrDefault("")
        return if (normalized.isEmpty()) fallback else normalized.substringAfterLast('/')
    }

    private fun validateServerKey(serverKey: String) {
        require(SERVER_KEY_REGEX.matches(serverKey)) { "Identificador de servidor no válido." }
    }
}
