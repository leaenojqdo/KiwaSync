package com.example.core.serve

import org.json.JSONObject

/**
 * Builds official rclone `fs` target strings and `serve/start` RC JSON payloads.
 *
 * Uses official rclone connection-string syntax (verified against rclone v1.76.1 `fs/fspath`):
 * - Single remote: `remote:` or `remote:sub/folder`
 * - Combine grouping: `:combine,upstreams='folder1=remote1:path1 "folder 2=remote2:path 2"':`
 * - Union grouping:   `:union,upstreams='remote1:path1 "remote2:path 2"':`
 *
 * Single quotes inside single-quoted option values are doubled (`'` -> `''`) per `fs/fspath/path_test.go`.
 */
object ServeTargetBuilder {

    fun buildFsTarget(config: LocalServerConfig): Result<String> = runCatching {
        when (config.targetMode) {
            ServeTargetMode.SINGLE_REMOTE -> {
                val cleanRemote = config.remoteName.trim().trimEnd(':')
                require(cleanRemote.isNotBlank()) { "Selecciona un remoto configurado." }
                require(!cleanRemote.contains(':') && !cleanRemote.startsWith('/')) {
                    "Nombre de remoto no válido: '$cleanRemote'."
                }
                val cleanPath = sanitizeRelativeRemotePath(config.remotePath)
                if (cleanPath.isEmpty()) "$cleanRemote:" else "$cleanRemote:$cleanPath"
            }

            ServeTargetMode.GROUPING_COMBINE -> {
                require(config.sources.size >= 2) {
                    "Una agrupación 'combine' necesita al menos 2 carpetas o remotos."
                }
                val seenMounts = mutableSetOf<String>()
                val parts = config.sources.map { src ->
                    val mount = src.mountName.trim().trim('/')
                    require(mount.isNotBlank()) { "Cada carpeta de la agrupación necesita un nombre visible." }
                    require(!mount.contains('/') && !mount.contains('\\') && !mount.contains('=')) {
                        "El nombre de carpeta '$mount' no puede contener '/', '\\' ni '='."
                    }
                    require(mount != "." && mount != "..") {
                        "Nombre de carpeta no válido: '$mount'."
                    }
                    require(seenMounts.add(mount.lowercase())) {
                        "Nombre de carpeta duplicado en la agrupación: '$mount'."
                    }
                    val remoteFs = formatRemoteFs(src.remoteName, src.remotePath)
                    quoteSpaceSepItem("$mount=$remoteFs")
                }
                ":combine,upstreams=${quoteConnectionStringValue(parts.joinToString(" "))}:"
            }

            ServeTargetMode.GROUPING_UNION -> {
                require(config.sources.size >= 2) {
                    "Una fusión 'union' necesita al menos 2 carpetas o remotos."
                }
                val parts = config.sources.map { src ->
                    val remoteFs = formatRemoteFs(src.remoteName, src.remotePath)
                    quoteSpaceSepItem(remoteFs)
                }
                ":union,upstreams=${quoteConnectionStringValue(parts.joinToString(" "))}:"
            }
        }
    }

    /**
     * Formats host and port for Go `net.Listen` (`addr` parameter in `serve/start`).
     * IPv6 literals are bracketed (`[::1]:8080`).
     */
    fun formatListenAddr(address: String, port: Int): String {
        val clean = address.trim().trim('[', ']')
        return if (clean.contains(':')) "[$clean]:$port" else "$clean:$port"
    }

    /**
     * Builds the real JSON payload for official rclone RC `serve/start`.
     * Caller MUST pass [passwordChars] transiently and zero it in `finally`.
     */
    fun buildServeStartParams(
        config: LocalServerConfig,
        passwordChars: CharArray? = null,
    ): Result<JSONObject> = buildFsTarget(config).mapCatching { fsTarget ->
        require(config.protocol.implementedInKiwaSync) {
            "El protocolo ${config.protocol.displayName} aún no está habilitado en esta versión de KiwaSync."
        }

        if (config.protocol == ServerProtocol.DLNA) {
            // Match exact flags defined in official rclone v1.76.1 cmd/serve/dlna/dlna.go.
            // Do NOT send HTTP/WebDAV-only flags (read_only, no_seek, user, pass, realm,
            // server_read_timeout, max_header_bytes) because rc.CheckParamsUsed rejects unused keys!
            val intervalSec = config.dlnaAnnounceIntervalSec.coerceIn(30, 3600)
            val json = JSONObject()
                .put("type", ServerProtocol.DLNA.rcloneType)
                .put("fs", fsTarget)
                .put("addr", formatListenAddr(config.listenAddress, config.port))
                .put("name", config.effectiveDlnaFriendlyName)
                .put("announce_interval", "${intervalSec}s")
                .put("log_trace", false)
                .put("vfs_cache_mode", config.vfsCachePreset.rcloneCacheMode)
                .put("vfs_read_chunk_size", "16M")
                .put("vfs_read_chunk_size_limit", "128M")
                .put("dir_cache_time", "5m")

            val ifaceName = config.dlnaInterfaceName.trim()
            if (ifaceName.isNotEmpty()) {
                json.put("interface", org.json.JSONArray().put(ifaceName))
            }
            // Android 11+ blocks Go's Netlink interface lookup. Pass the framework snapshot.
            if (config.dlnaInterfaceIndex > 0) {
                require(ifaceName.isNotEmpty()) { "Falta el nombre de la interfaz Wi-Fi DLNA." }
                require(config.dlnaInterfaceMtu > 0) { "MTU de interfaz Wi-Fi no válido." }
                require(config.dlnaInterfaceIpv4PrefixLength in 1..32) { "Prefijo IPv4 de interfaz Wi-Fi no válido." }
                json.put("interface_index", config.dlnaInterfaceIndex)
                json.put("interface_mtu", config.dlnaInterfaceMtu)
                json.put("interface_ipv4", config.listenAddress)
                json.put("interface_prefix_length", config.dlnaInterfaceIpv4PrefixLength)
            }

            val maxSize = config.vfsCachePreset.cacheMaxSize
            if (config.vfsCachePreset != VfsCachePreset.STREAM_OFF && maxSize != null) {
                json.put("vfs_cache_max_size", maxSize)
                json.put("vfs_cache_max_age", "30m")
            }
            return@mapCatching json
        }

        val readOnly = config.effectiveReadOnly
        // Official rclone WebDAV needs at least "writes" cache mode for reliable writes on cloud backends.
        val effectiveCacheMode = if (!readOnly && config.vfsCachePreset == VfsCachePreset.STREAM_OFF) {
            "writes"
        } else {
            config.vfsCachePreset.rcloneCacheMode
        }

        val json = JSONObject()
            .put("type", config.protocol.rcloneType)
            .put("fs", fsTarget)
            .put("addr", formatListenAddr(config.listenAddress, config.port))
            .put("read_only", readOnly)
            .put("no_seek", false)
            .put("vfs_cache_mode", effectiveCacheMode)
            .put("vfs_read_chunk_size", "16M")
            .put("vfs_read_chunk_size_limit", "128M")
            .put("dir_cache_time", "5m")
            .put("server_read_timeout", "0s")
            .put("server_write_timeout", "0s")
            .put("max_header_bytes", 16384)

        val maxSize = config.vfsCachePreset.cacheMaxSize
        if (effectiveCacheMode != "off" && maxSize != null) {
            json.put("vfs_cache_max_size", maxSize)
            json.put("vfs_cache_max_age", "30m")
        }

        if (config.protocol.supportsBasicAuth && config.authEnabled) {
            val user = config.authUsername.trim()
            require(user.isNotEmpty()) { "Introduce un usuario para la autenticación HTTP." }
            require(passwordChars != null && passwordChars.isNotEmpty()) {
                "Introduce una contraseña para la autenticación HTTP."
            }
            json.put("realm", "KiwaSync")
            json.put("user", user)
            json.put("pass", String(passwordChars))
        }

        json
    }

    /**
     * Produces a log-safe copy of `serve/start` params with credentials removed.
     */
    fun redactParamsForLog(params: JSONObject): JSONObject {
        val safe = JSONObject(params.toString())
        if (safe.has("pass")) safe.put("pass", "[REDACTED]")
        if (safe.has("htpasswd")) safe.put("htpasswd", "[REDACTED]")
        return safe
    }

    /**
     * Formats client-facing access URLs (without embedding passwords!).
     */
    fun buildAccessUrls(
        config: LocalServerConfig,
        lanAddresses: List<String>,
    ): List<String> {
        val scheme = config.protocol.urlScheme
        val port = config.port
        val userPrefix = if (config.authEnabled && config.authUsername.isNotBlank()) {
            "${config.authUsername.trim()}@"
        } else {
            ""
        }
        val bind = config.listenAddress.trim().trim('[', ']')
        val hosts = when {
            bind == "0.0.0.0" || bind == "::" -> {
                val lan = lanAddresses.filter { it.isNotBlank() }.distinct()
                if (lan.isEmpty()) listOf("127.0.0.1") else listOf("127.0.0.1") + lan
            }
            bind.contains(':') -> listOf("[$bind]")
            else -> listOf(bind)
        }
        return hosts.map { host -> "$scheme://$userPrefix$host:$port/" }
    }

    private fun formatRemoteFs(remoteName: String, remotePath: String): String {
        val cleanRemote = remoteName.trim().trimEnd(':')
        require(cleanRemote.isNotBlank()) { "Hay un elemento en la agrupación sin remoto seleccionado." }
        require(!cleanRemote.contains(':')) { "Nombre de remoto inválido: '$cleanRemote'." }
        val cleanPath = sanitizeRelativeRemotePath(remotePath)
        return if (cleanPath.isEmpty()) "$cleanRemote:" else "$cleanRemote:$cleanPath"
    }

    fun sanitizeRelativeRemotePath(raw: String): String {
        val trimmed = raw.trim().replace('\\', '/').trim('/')
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        require(segments.none { it == "." || it == ".." }) {
            "La ruta remota no puede contener segmentos '.' ni '..'."
        }
        return segments.joinToString("/")
    }

    private fun quoteSpaceSepItem(item: String): String {
        val needsQuotes = item.any { it.isWhitespace() || it == '"' || it == '\'' || it == ',' }
        if (!needsQuotes) return item
        val escaped = item.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    private fun quoteConnectionStringValue(value: String): String =
        "'" + value.replace("'", "''") + "'"
}
