package com.example.core.dlna

import java.security.MessageDigest
import java.util.UUID

/**
 * Generates and inspects UPnP AV `MediaServer:1` root device description XML.
 * Includes Samsung-compatible named XML entities and strict escaping to prevent XML injection.
 */
object DlnaDeviceXml {
    const val MEDIA_SERVER_DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaServer:1"
    const val CONTENT_DIRECTORY_SERVICE_TYPE = "urn:schemas-upnp-org:service:ContentDirectory:1"
    const val CONNECTION_MANAGER_SERVICE_TYPE = "urn:schemas-upnp-org:service:ConnectionManager:1"
    const val MS_MEDIA_RECEIVER_REGISTRAR_SERVICE_TYPE = "urn:microsoft.com:service:X_MS_MediaReceiverRegistrar:1"

    /**
     * Generates a random stable UUID v4 string suitable for persistent storage in Room.
     */
    fun generateStableUuid(): String = UUID.randomUUID().toString()

    /**
     * Computes the exact deterministic UUID derived by upstream rclone v1.76.1
     * (`cmd/serve/dlna/dlna_util.go#makeDeviceUUID`), which hashes `friendlyName` with MD5
     * and formats it with `anacrolix/dms/upnp.FormatUUID`.
     * Used to warn the user if two DLNA servers share the same friendly name (which would
     * collide in upstream `rclone serve dlna`).
     */
    fun computeRcloneMd5Uuid(friendlyName: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(friendlyName.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    fun buildRootDescriptionXml(
        uuid: String,
        friendlyName: String,
        manufacturer: String = "KiwaSync",
        modelName: String = "KiwaSync rclone DMS",
        modelNumber: String = "1.0",
        serialNumber: String = uuid.take(12),
        controlUrl: String = "/ctl",
        contentDirectoryScpdUrl: String = "/static/ContentDirectory.xml",
        connectionManagerScpdUrl: String = "/static/ConnectionManager.xml",
    ): String {
        val cleanUuid = normalizeUuid(uuid)
        val escName = escapeXml(friendlyName.ifBlank { "KiwaSync Media" })
        val escManufacturer = escapeXml(manufacturer)
        val escModel = escapeXml(modelName)
        val escModelNum = escapeXml(modelNumber)
        val escSerial = escapeXml(serialNumber)
        val escControl = escapeXml(controlUrl)
        val escCdsScpd = escapeXml(contentDirectoryScpdUrl)
        val escCmsScpd = escapeXml(connectionManagerScpdUrl)

        return buildString(1024) {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("\n")
            append("""<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">""")
            append("\n  <specVersion><major>1</major><minor>0</minor></specVersion>")
            append("\n  <device>")
            append("\n    <deviceType>").append(MEDIA_SERVER_DEVICE_TYPE).append("</deviceType>")
            append("\n    <friendlyName>").append(escName).append("</friendlyName>")
            append("\n    <manufacturer>").append(escManufacturer).append("</manufacturer>")
            append("\n    <modelDescription>KiwaSync Digital Media Server (rclone)</modelDescription>")
            append("\n    <modelName>").append(escModel).append("</modelName>")
            append("\n    <modelNumber>").append(escModelNum).append("</modelNumber>")
            append("\n    <serialNumber>").append(escSerial).append("</serialNumber>")
            append("\n    <UDN>uuid:").append(escapeXml(cleanUuid)).append("</UDN>")
            append("\n    <dlna:X_DLNADOC xmlns:dlna=\"urn:schemas-dlna-org:device-1-0\">DMS-1.50</dlna:X_DLNADOC>")
            append("\n    <serviceList>")
            appendService(
                serviceType = CONTENT_DIRECTORY_SERVICE_TYPE,
                serviceId = "urn:upnp-org:serviceId:ContentDirectory",
                scpdUrl = escCdsScpd,
                controlUrl = escControl,
                eventSubUrl = "/evt/ContentDirectory",
            )
            appendService(
                serviceType = CONNECTION_MANAGER_SERVICE_TYPE,
                serviceId = "urn:upnp-org:serviceId:ConnectionManager",
                scpdUrl = escCmsScpd,
                controlUrl = escControl,
                eventSubUrl = "/evt/ConnectionManager",
            )
            append("\n    </serviceList>")
            append("\n  </device>")
            append("\n</root>")
        }
    }

    private fun StringBuilder.appendService(
        serviceType: String,
        serviceId: String,
        scpdUrl: String,
        controlUrl: String,
        eventSubUrl: String,
    ) {
        append("\n      <service>")
        append("\n        <serviceType>").append(serviceType).append("</serviceType>")
        append("\n        <serviceId>").append(serviceId).append("</serviceId>")
        append("\n        <SCPDURL>").append(scpdUrl).append("</SCPDURL>")
        append("\n        <controlURL>").append(controlUrl).append("</controlURL>")
        append("\n        <eventSubURL>").append(eventSubUrl).append("</eventSubURL>")
        append("\n      </service>")
    }

    fun normalizeUuid(raw: String): String =
        raw.trim().removePrefix("uuid:").removePrefix("UUID:")

    /**
     * Escapes XML using named entities (preferred by strict Samsung/LG TV parsers).
     */
    fun escapeXml(input: String): String = buildString(input.length + 16) {
        for (ch in input) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> if (ch == '\t' || ch == '\n' || ch == '\r' || ch.code >= 0x20) {
                    append(ch)
                }
            }
        }
    }

    data class ParsedDeviceInfo(
        val friendlyName: String?,
        val udn: String?,
        val modelName: String?,
        val hasContentDirectory: Boolean,
        val hasConnectionManager: Boolean,
    )

    fun parseRootDescription(xml: String): ParsedDeviceInfo {
        fun tagValue(tag: String): String? {
            val regex = Regex("""<$tag[^>]*>([^<]*)</$tag>""", RegexOption.IGNORE_CASE)
            return regex.find(xml)?.groupValues?.get(1)?.trim()
                ?.replace("&amp;", "&")
                ?.replace("&lt;", "<")
                ?.replace("&gt;", ">")
                ?.replace("&quot;", "\"")
                ?.replace("&apos;", "'")
        }
        return ParsedDeviceInfo(
            friendlyName = tagValue("friendlyName"),
            udn = tagValue("UDN"),
            modelName = tagValue("modelName"),
            hasContentDirectory = xml.contains("ContentDirectory:1"),
            hasConnectionManager = xml.contains("ConnectionManager:1"),
        )
    }
}
