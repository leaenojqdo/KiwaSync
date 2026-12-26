package com.example.core.remote

import com.example.engine.RcloneRcClient
import com.example.feature.remotes.RemoteErrorClassifier
import com.example.feature.remotes.RemoteHealthStatus

/**
 * Safe utilities for formatting, joining, and navigating rclone remote logical paths.
 *
 * Respects the configured logical root of each remote (e.g. `remote:`): never injects
 * hardcoded subfolder prefixes such as `v-data` automatically.
 */
object RemotePathUtils {

    fun cleanRemoteName(raw: String): String =
        raw.trim().trimEnd(':')

    /**
     * Normalizes a relative path inside a remote, rejecting `.` and `..` traversal segments.
     */
    fun normalizeRelativePath(raw: String): String {
        val trimmed = raw.trim().replace('\\', '/').trim('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        require(segments.none { it == "." || it == ".." }) {
            "La ruta remota no puede contener segmentos '.' ni '..'."
        }
        return segments.joinToString("/")
    }

    /**
     * Formats an official rclone fs target string (`remote:` or `remote:sub/folder`).
     */
    fun buildRcloneFs(remoteName: String, relativePath: String = ""): String {
        val remote = cleanRemoteName(remoteName)
        require(remote.isNotBlank()) { "Selecciona un remoto configurado." }
        require(!remote.contains(':')) { "Nombre de remoto inválido: '$remote'." }
        val normalized = normalizeRelativePath(relativePath)
        return if (normalized.isEmpty()) "$remote:" else "$remote:$normalized"
    }

    /**
     * Formats a user-facing path preserving logical root clarity, e.g.:
     * - root: `"Mi Drive:/"`
     * - subfolder: `"Mi Drive:/v-data/Películas"`
     */
    fun formatRemoteDisplayPath(remoteName: String, relativePath: String = ""): String {
        val remote = cleanRemoteName(remoteName)
        if (remote.isBlank()) return "Sin remoto seleccionado"
        val normalized = runCatching { normalizeRelativePath(relativePath) }.getOrDefault(
            relativePath.trim().trim('/'),
        )
        return if (normalized.isEmpty()) "$remote:/" else "$remote:/$normalized"
    }

    fun formatRemoteDisplayFromFs(fs: String): String {
        val trimmed = fs.trim()
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0) return trimmed
        val remote = trimmed.substring(0, colonIdx)
        val path = trimmed.substring(colonIdx + 1)
        return formatRemoteDisplayPath(remote, path)
    }

    /**
     * Safely joins a base remote subfolder with a relative entry path.
     */
    fun joinRemotePath(basePath: String, entryRelativePath: String): String {
        val base = normalizeRelativePath(basePath)
        val entry = normalizeRelativePath(entryRelativePath)
        return when {
            base.isEmpty() -> entry
            entry.isEmpty() -> base
            else -> "$base/$entry"
        }
    }

    fun parentPath(currentPath: String): String {
        val normalized = runCatching { normalizeRelativePath(currentPath) }.getOrDefault("")
        if (normalized.isEmpty()) return ""
        return normalized.substringBeforeLast('/', "")
    }

    fun normalizeFsForList(remoteName: String): String =
        RcloneRcClient.normalizeFs(cleanRemoteName(remoteName))

    fun classifyListError(error: Throwable?, message: String = error?.message.orEmpty()): RemoteHealthStatus =
        RemoteErrorClassifier.classify(error = error, message = message)

    fun userFriendlyErrorTitle(health: RemoteHealthStatus): String = when (health) {
        RemoteHealthStatus.AUTH_EXPIRED -> "Autenticación vencida o revocada"
        RemoteHealthStatus.PERMISSION_DENIED -> "Permiso o acceso denegado"
        RemoteHealthStatus.NETWORK_ERROR -> "Error de conexión"
        RemoteHealthStatus.CONFIG_ERROR -> "Error de configuración del remoto"
        RemoteHealthStatus.UNAVAILABLE -> "Remoto no disponible"
        else -> "No se pudo leer la carpeta"
    }

    fun userFriendlyErrorHint(health: RemoteHealthStatus): String = when (health) {
        RemoteHealthStatus.AUTH_EXPIRED ->
            "El token del remoto expiró o fue revocado. Ve a Remotos → menú ⋮ → «Reconectar» antes de continuar."
        RemoteHealthStatus.PERMISSION_DENIED ->
            "Tu cuenta no tiene permisos suficientes para listar esta carpeta en el proveedor."
        RemoteHealthStatus.NETWORK_ERROR ->
            "Comprueba tu conexión a Internet o DNS y vuelve a intentarlo."
        RemoteHealthStatus.CONFIG_ERROR ->
            "Revisa los parámetros del remoto en la sección Remotos."
        RemoteHealthStatus.UNAVAILABLE ->
            "El proveedor devolvió un error temporal o no está disponible ahora."
        else -> "Vuelve a intentarlo en unos segundos."
    }
}
