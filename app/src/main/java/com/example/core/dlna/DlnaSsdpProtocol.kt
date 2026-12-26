package com.example.core.dlna

/**
 * SSDP (Simple Service Discovery Protocol) message builder & parser
 * for multicast `239.255.255.250:1900` discovery, `M-SEARCH` responses, and `NOTIFY` renewals.
 */
object DlnaSsdpProtocol {
    const val MULTICAST_ADDRESS = "239.255.255.250"
    const val MULTICAST_PORT = 1900
    const val SERVER_HEADER = "Linux/3.4 DLNADOC/1.50 UPnP/1.0 DMS/1.0 KiwaSync"

    val ADVERTISED_TARGETS: List<String> = listOf(
        "upnp:rootdevice",
        DlnaDeviceXml.MEDIA_SERVER_DEVICE_TYPE,
        DlnaDeviceXml.CONTENT_DIRECTORY_SERVICE_TYPE,
        DlnaDeviceXml.CONNECTION_MANAGER_SERVICE_TYPE,
    )

    data class MSearchRequest(
        val searchTarget: String,
        val maxWaitSeconds: Int,
        val man: String,
    )

    enum class NotifySubtype(val ntsValue: String) {
        ALIVE("ssdp:alive"),
        BYEBYE("ssdp:byebye"),
    }

    fun parseMSearch(rawPacket: String): MSearchRequest? {
        val lines = rawPacket.split("\r\n", "\n")
        val requestLine = lines.firstOrNull()?.trim() ?: return null
        if (!requestLine.startsWith("M-SEARCH ", ignoreCase = true)) return null

        val headers = mutableMapOf<String, String>()
        for (line in lines.drop(1)) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim().uppercase()
            val value = line.substring(idx + 1).trim()
            headers[key] = value
        }

        val man = headers["MAN"]?.trim('"') ?: return null
        if (!man.equals("ssdp:discover", ignoreCase = true)) return null
        val st = headers["ST"]?.takeIf { it.isNotBlank() } ?: return null
        val mx = headers["MX"]?.toIntOrNull()?.coerceIn(1, 120) ?: 1
        return MSearchRequest(searchTarget = st, maxWaitSeconds = mx, man = man)
    }

    fun matchingTargetsFor(uuid: String, searchTarget: String): List<String> {
        val cleanUuid = "uuid:${DlnaDeviceXml.normalizeUuid(uuid)}"
        val allTargets = ADVERTISED_TARGETS + cleanUuid
        return when {
            searchTarget.equals("ssdp:all", ignoreCase = true) -> allTargets.distinct()
            allTargets.any { it.equals(searchTarget, ignoreCase = true) } -> listOf(searchTarget)
            else -> emptyList()
        }
    }

    fun buildMSearchResponse(
        uuid: String,
        locationUrl: String,
        searchTarget: String,
        maxAgeSeconds: Int = 1800,
    ): String {
        val cleanUuid = DlnaDeviceXml.normalizeUuid(uuid)
        val usn = if (searchTarget.equals("uuid:$cleanUuid", ignoreCase = true)) {
            "uuid:$cleanUuid"
        } else {
            "uuid:$cleanUuid::$searchTarget"
        }
        return buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("CACHE-CONTROL: max-age=").append(maxAgeSeconds.coerceAtLeast(60)).append("\r\n")
            append("EXT:\r\n")
            append("LOCATION: ").append(locationUrl).append("\r\n")
            append("SERVER: ").append(SERVER_HEADER).append("\r\n")
            append("ST: ").append(searchTarget).append("\r\n")
            append("USN: ").append(usn).append("\r\n")
            append("\r\n")
        }
    }

    fun buildNotifyPacket(
        uuid: String,
        locationUrl: String,
        notificationType: String,
        subtype: NotifySubtype,
        maxAgeSeconds: Int = 1800,
    ): String {
        val cleanUuid = DlnaDeviceXml.normalizeUuid(uuid)
        val usn = if (notificationType.equals("uuid:$cleanUuid", ignoreCase = true)) {
            "uuid:$cleanUuid"
        } else {
            "uuid:$cleanUuid::$notificationType"
        }
        return buildString {
            append("NOTIFY * HTTP/1.1\r\n")
            append("HOST: ").append(MULTICAST_ADDRESS).append(':').append(MULTICAST_PORT).append("\r\n")
            if (subtype == NotifySubtype.ALIVE) {
                append("CACHE-CONTROL: max-age=").append(maxAgeSeconds.coerceAtLeast(60)).append("\r\n")
                append("LOCATION: ").append(locationUrl).append("\r\n")
                append("SERVER: ").append(SERVER_HEADER).append("\r\n")
            }
            append("NT: ").append(notificationType).append("\r\n")
            append("NTS: ").append(subtype.ntsValue).append("\r\n")
            append("USN: ").append(usn).append("\r\n")
            append("\r\n")
        }
    }

    fun buildNotifyBurst(
        uuid: String,
        locationUrl: String,
        subtype: NotifySubtype,
        maxAgeSeconds: Int = 1800,
    ): List<String> {
        val cleanUuid = "uuid:${DlnaDeviceXml.normalizeUuid(uuid)}"
        return (ADVERTISED_TARGETS + cleanUuid).distinct().map { nt ->
            buildNotifyPacket(uuid, locationUrl, nt, subtype, maxAgeSeconds)
        }
    }
}
