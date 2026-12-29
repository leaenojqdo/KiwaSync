package com.example.core.serve

import androidx.compose.runtime.Immutable

/**
 * Extensible registry of official `rclone serve` protocols.
 *
 * [WEBDAV], [HTTP], and [DLNA] are enabled and registered in
 * `native/rclone-android/patches/kiwasync_env.go`. [FTP] remains
 * declared as an architectural descriptor so it can be activated later
 * through the exact same `serve/` RC bridge without redesigning storage or UI.
 */
enum class ServerProtocol(
    val rcloneType: String,
    val displayName: String,
    val defaultPort: Int,
    val urlScheme: String,
    val supportsWrite: Boolean,
    val supportsBasicAuth: Boolean,
    val implementedInKiwaSync: Boolean,
    val kodiHint: String,
    val shortDescription: String,
) {
    WEBDAV(
        rcloneType = "webdav",
        displayName = "WebDAV",
        defaultPort = 8080,
        urlScheme = "http",
        supportsWrite = true,
        supportsBasicAuth = true,
        implementedInKiwaSync = true,
        kodiHint = "En Kodi: Añadir fuente → Explorar → Añadir ubicación de red → Protocolo: Servidor WebDAV (HTTP).",
        shortDescription = "Ideal para Kodi y exploradores de archivos. Admite streaming con Range y lectura/escritura opcional.",
    ),
    HTTP(
        rcloneType = "http",
        displayName = "HTTP",
        defaultPort = 8081,
        urlScheme = "http",
        supportsWrite = false,
        supportsBasicAuth = true,
        implementedInKiwaSync = true,
        kodiHint = "En Kodi: Añadir fuente → Explorar → Añadir ubicación de red → Protocolo: Servidor web (HTTP).",
        shortDescription = "Solo lectura. Ligero y compatible con navegadores, reproductores y Kodi.",
    ),
    FTP(
        rcloneType = "ftp",
        displayName = "FTP",
        defaultPort = 2121,
        urlScheme = "ftp",
        supportsWrite = true,
        supportsBasicAuth = true,
        implementedInKiwaSync = false,
        kodiHint = "Próximamente: disponible en rclone oficial (cmd/serve/ftp) mediante la misma API serve/*.",
        shortDescription = "Preparado en arquitectura; pendiente de habilitar en compilación nativa.",
    ),
    DLNA(
        rcloneType = "dlna",
        displayName = "DLNA / UPnP",
        defaultPort = 7879,
        urlScheme = "http",
        supportsWrite = false,
        supportsBasicAuth = false,
        implementedInKiwaSync = true,
        kodiHint = "En TVs, Kodi o VLC: busca automáticamente servidores UPnP/DLNA en la misma red Wi-Fi (SSDP 239.255.255.250:1900).",
        shortDescription = "Servidor multimedia solo lectura para TV y Kodi mediante SSDP/UPnP AV oficial de rclone. Sin transcodificación.",
    );

    companion object {
        fun fromStorage(value: String?): ServerProtocol =
            entries.firstOrNull { it.rcloneType.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: WEBDAV

        val activeProtocols: List<ServerProtocol>
            get() = entries.filter { it.implementedInKiwaSync }

        val plannedProtocols: List<ServerProtocol>
            get() = entries.filter { !it.implementedInKiwaSync }
    }
}

/**
 * How the shared root is constructed using official rclone backend capabilities.
 */
enum class ServeTargetMode(
    val storageValue: String,
    val displayName: String,
    val shortDescription: String,
) {
    SINGLE_REMOTE(
        storageValue = "single",
        displayName = "Remoto / carpeta",
        shortDescription = "Comparte la raíz o una subcarpeta de cualquier remoto (incluye crypt, union y otros).",
    ),
    GROUPING_COMBINE(
        storageValue = "combine",
        displayName = "Agrupación (combine)",
        shortDescription = "Expone varias carpetas de distintas nubes como subcarpetas con nombre propio en un mismo servidor.",
    ),
    GROUPING_UNION(
        storageValue = "union",
        displayName = "Fusión (union)",
        shortDescription = "Mezcla el contenido de varias nubes o carpetas en una única vista de árbol combinada.",
    );

    companion object {
        fun fromStorage(value: String?): ServeTargetMode =
            entries.firstOrNull { it.storageValue.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: SINGLE_REMOTE
    }
}

/**
 * VFS caching mode tailored for media streaming on modest Android devices.
 * Even in [FULL_BOUNDED], rclone uses sparse chunked reads so videos start playing
 * without downloading the entire file first.
 */
enum class VfsCachePreset(
    val storageValue: String,
    val rcloneCacheMode: String,
    val displayName: String,
    val shortDescription: String,
    val cacheMaxSize: String?,
) {
    STREAM_OFF(
        storageValue = "off",
        rcloneCacheMode = "off",
        displayName = "Streaming directo (sin caché)",
        shortDescription = "Menor uso de espacio. Lee por rangos HTTP (Range) sin descargar el archivo completo.",
        cacheMaxSize = null,
    ),
    MINIMAL(
        storageValue = "minimal",
        rcloneCacheMode = "minimal",
        displayName = "Caché mínima",
        shortDescription = "Equilibrio para remotos lentos o escritura ocasional en WebDAV.",
        cacheMaxSize = "256M",
    ),
    FULL_BOUNDED(
        storageValue = "full",
        rcloneCacheMode = "full",
        displayName = "Caché acotada (512 MiB)",
        shortDescription = "Caché dispersa por bloques para saltos de vídeo más fluidos en Kodi, con límite de tamaño.",
        cacheMaxSize = "512M",
    );

    companion object {
        fun fromStorage(value: String?): VfsCachePreset =
            entries.firstOrNull {
                it.storageValue.equals(value, ignoreCase = true) || it.rcloneCacheMode.equals(value, ignoreCase = true)
            } ?: STREAM_OFF
    }
}

enum class LocalServerState(val displayLabel: String) {
    STOPPED("Detenido"),
    STARTING("Iniciando"),
    RUNNING("Activo"),
    ERROR("Error"),
}

@Immutable
data class ServerSource(
    val id: Long = 0,
    val mountName: String,
    val remoteName: String,
    val remotePath: String = "",
)

/**
 * Domain configuration for a local server. Does NOT embed plaintext passwords;
 * passwords are sealed via [ServerCredentialStore] and passed transiently at start time.
 */
@Immutable
data class LocalServerConfig(
    val id: Long = 0,
    val name: String,
    val protocol: ServerProtocol = ServerProtocol.WEBDAV,
    val targetMode: ServeTargetMode = ServeTargetMode.SINGLE_REMOTE,
    val remoteName: String = "",
    val remotePath: String = "",
    val sources: List<ServerSource> = emptyList(),
    val listenAddress: String = DEFAULT_LISTEN_ADDRESS,
    val port: Int = ServerProtocol.WEBDAV.defaultPort,
    val readOnly: Boolean = true,
    val authEnabled: Boolean = false,
    val authUsername: String = "",
    val hasStoredPassword: Boolean = false,
    val vfsCachePreset: VfsCachePreset = VfsCachePreset.STREAM_OFF,
    val dlnaUuid: String = "",
    val dlnaFriendlyName: String = "",
    val dlnaInterfaceName: String = "",
    // Runtime-only Android interface snapshot; never persisted.
    val dlnaInterfaceIndex: Int = 0,
    val dlnaInterfaceMtu: Int = 0,
    val dlnaInterfaceIpv4PrefixLength: Int = 0,
    val dlnaAnnounceIntervalSec: Int = DEFAULT_DLNA_ANNOUNCE_INTERVAL_SEC,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val isExposedBeyondLoopback: Boolean
        get() = ServerValidator.isNonLoopbackAddress(listenAddress)

    val effectiveReadOnly: Boolean
        get() = if (!protocol.supportsWrite) true else readOnly

    val effectiveDlnaFriendlyName: String
        get() = dlnaFriendlyName.trim().ifBlank { name.trim().ifBlank { "KiwaSync Media" } }

    val effectiveDlnaRcloneUuid: String
        get() = com.example.core.dlna.DlnaDeviceXml.computeRcloneMd5Uuid(effectiveDlnaFriendlyName)

    fun targetDisplaySummary(): String = when (targetMode) {
        ServeTargetMode.SINGLE_REMOTE -> {
            val cleanRemote = remoteName.trimEnd(':')
            val cleanPath = remotePath.trim().trimStart('/')
            if (cleanPath.isEmpty()) "$cleanRemote:/" else "$cleanRemote:/$cleanPath"
        }
        ServeTargetMode.GROUPING_COMBINE -> {
            "Combine (${sources.size}): " + sources.joinToString(", ") { it.mountName }
        }
        ServeTargetMode.GROUPING_UNION -> {
            "Union (${sources.size}): " + sources.joinToString(", ") {
                val p = it.remotePath.trim().trimStart('/')
                if (p.isEmpty()) "${it.remoteName}:" else "${it.remoteName}:$p"
            }
        }
    }

    companion object {
        const val DEFAULT_LISTEN_ADDRESS = "127.0.0.1"
        const val ALL_IPV4_ADDRESS = "0.0.0.0"
        const val IPV6_LOOPBACK_ADDRESS = "::1"
        const val DEFAULT_DLNA_ANNOUNCE_INTERVAL_SEC = 300
    }
}

@Immutable
data class LocalServerRuntimeInfo(
    val serverId: Long,
    val state: LocalServerState = LocalServerState.STOPPED,
    val rcloneServeId: String? = null,
    val boundAddress: String? = null,
    val accessUrls: List<String> = emptyList(),
    val errorMessage: String? = null,
    val startedAtMs: Long? = null,
)

/**
 * Redacted summary of a server returned by official rclone RC `serve/list`.
 * Deliberately excludes raw `params` so passwords can never leak into UI or logs.
 */
@Immutable
data class ActiveRcloneServeSummary(
    val id: String,
    val type: String,
    val addr: String,
    val fsTarget: String,
)
