package com.example.core.dlna

import java.net.URLEncoder

/**
 * SOAP / UPnP AV helpers for `ContentDirectory:1`, `ConnectionManager:1`,
 * DIDL-Lite XML generation, pagination, and HTTP byte-range parsing.
 */
object DlnaSoapProtocol {

    const val ERR_INVALID_ACTION = 401
    const val ERR_INVALID_ARGS = 402
    const val ERR_NO_SUCH_OBJECT = 701

    data class SoapActionHeader(
        val serviceType: String,
        val actionName: String,
    )

    data class BrowseRequest(
        val objectId: String,
        val browseFlag: String,
        val filter: String,
        val startingIndex: Int,
        val requestedCount: Int,
    )

    data class DidlEntry(
        val objectId: String,
        val parentId: String,
        val title: String,
        val isContainer: Boolean,
        val childCount: Int? = null,
        val upnpClass: String = if (isContainer) "object.container.storageFolder" else "object.item",
        val resourceUrl: String? = null,
        val protocolInfo: String? = null,
        val sizeBytes: Long? = null,
        val durationMs: Long? = null,
        val resolution: String? = null,
        val dateIso: String? = null,
    )

    data class ParsedBrowseItem(
        val objectId: String,
        val title: String,
        val isContainer: Boolean,
        val upnpClass: String,
        val resourceUrl: String?,
        val protocolInfo: String?,
        val sizeBytes: Long?,
    )

    data class ParsedBrowseResponse(
        val items: List<ParsedBrowseItem>,
        val numberReturned: Int,
        val totalMatches: Int,
        val updateId: String,
    )

    sealed class RangeParseResult {
        data object NoRange : RangeParseResult()
        data class Satisfiable(val start: Long, val endInclusive: Long, val totalSize: Long) : RangeParseResult() {
            val contentLength: Long get() = (endInclusive - start) + 1L
            val contentRangeHeader: String get() = "bytes $start-$endInclusive/$totalSize"
        }
        data class Unsatisfiable(val totalSize: Long) : RangeParseResult() {
            val contentRangeHeader: String get() = "bytes */$totalSize"
        }
    }

    fun parseSoapActionHeader(raw: String?): SoapActionHeader? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().trim('"')
        val hashIdx = cleaned.lastIndexOf('#')
        if (hashIdx <= 0 || hashIdx >= cleaned.lastIndex) return null
        return SoapActionHeader(
            serviceType = cleaned.substring(0, hashIdx),
            actionName = cleaned.substring(hashIdx + 1),
        )
    }

    fun buildBrowseRequestEnvelope(
        objectId: String = "0",
        browseFlag: String = "BrowseDirectChildren",
        filter: String = "*",
        startingIndex: Int = 0,
        requestedCount: Int = 50,
        sortCriteria: String = "",
    ): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        append("<s:Body>")
        append("""<u:Browse xmlns:u="${DlnaDeviceXml.CONTENT_DIRECTORY_SERVICE_TYPE}">""")
        append("<ObjectID>").append(DlnaDeviceXml.escapeXml(objectId)).append("</ObjectID>")
        append("<BrowseFlag>").append(DlnaDeviceXml.escapeXml(browseFlag)).append("</BrowseFlag>")
        append("<Filter>").append(DlnaDeviceXml.escapeXml(filter)).append("</Filter>")
        append("<StartingIndex>").append(startingIndex.coerceAtLeast(0)).append("</StartingIndex>")
        append("<RequestedCount>").append(requestedCount.coerceAtLeast(0)).append("</RequestedCount>")
        append("<SortCriteria>").append(DlnaDeviceXml.escapeXml(sortCriteria)).append("</SortCriteria>")
        append("</u:Browse>")
        append("</s:Body></s:Envelope>")
    }

    fun buildSimpleRequestEnvelope(serviceType: String, actionName: String): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        append("<s:Body>")
        append("""<u:$actionName xmlns:u="$serviceType"></u:$actionName>""")
        append("</s:Body></s:Envelope>")
    }

    fun parseBrowseRequest(xml: String): BrowseRequest? {
        fun extract(tag: String): String? =
            Regex("""<(?:\w+:)?$tag[^>]*>([^<]*)</(?:\w+:)?$tag>""", RegexOption.IGNORE_CASE)
                .find(xml)?.groupValues?.get(1)?.trim()

        val objectId = extract("ObjectID").orEmpty().ifBlank { "0" }
        val browseFlag = extract("BrowseFlag") ?: return null
        val filter = extract("Filter") ?: "*"
        val start = extract("StartingIndex")?.toIntOrNull() ?: return null
        val count = extract("RequestedCount")?.toIntOrNull() ?: return null
        if (start < 0 || count < 0) return null
        return BrowseRequest(
            objectId = objectId,
            browseFlag = browseFlag,
            filter = filter,
            startingIndex = start,
            requestedCount = count,
        )
    }

    fun buildDidlLite(entries: List<DidlEntry>): String = buildString(256 + entries.size * 220) {
        append(
            """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" """ +
                """xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" """ +
                """xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """ +
                """xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/">""",
        )
        for (entry in entries) {
            val id = DlnaDeviceXml.escapeXml(entry.objectId)
            val parentId = DlnaDeviceXml.escapeXml(entry.parentId)
            val title = DlnaDeviceXml.escapeXml(entry.title)
            val cls = DlnaDeviceXml.escapeXml(entry.upnpClass)
            if (entry.isContainer) {
                val childAttr = entry.childCount?.let { """ childCount="$it"""" }.orEmpty()
                append("""<container id="$id" parentID="$parentId" restricted="1"$childAttr>""")
                append("<dc:title>").append(title).append("</dc:title>")
                append("<upnp:class>").append(cls).append("</upnp:class>")
                entry.dateIso?.let { append("<dc:date>").append(DlnaDeviceXml.escapeXml(it)).append("</dc:date>") }
                append("</container>")
            } else {
                append("""<item id="$id" parentID="$parentId" restricted="1">""")
                append("<dc:title>").append(title).append("</dc:title>")
                append("<upnp:class>").append(cls).append("</upnp:class>")
                entry.dateIso?.let { append("<dc:date>").append(DlnaDeviceXml.escapeXml(it)).append("</dc:date>") }
                if (!entry.resourceUrl.isNullOrBlank()) {
                    val proto = DlnaDeviceXml.escapeXml(
                        entry.protocolInfo ?: DlnaProtocolInfo.buildProtocolInfo("application/octet-stream"),
                    )
                    val sizeAttr = entry.sizeBytes?.let { """ size="$it"""" }.orEmpty()
                    val durAttr = entry.durationMs?.let { """ duration="${DlnaProtocolInfo.formatDurationForDidl(it)}"""" }.orEmpty()
                    val resAttr = entry.resolution?.let { """ resolution="${DlnaDeviceXml.escapeXml(it)}"""" }.orEmpty()
                    append("""<res protocolInfo="$proto"$sizeAttr$durAttr$resAttr>""")
                    append(DlnaDeviceXml.escapeXml(entry.resourceUrl))
                    append("</res>")
                }
                append("</item>")
            }
        }
        append("</DIDL-Lite>")
    }

    fun buildBrowseResponseEnvelope(
        allEntries: List<DidlEntry>,
        startingIndex: Int,
        requestedCount: Int,
        updateId: String = "1",
    ): String {
        val totalMatches = allEntries.size
        val start = startingIndex.coerceIn(0, totalMatches)
        val sliced = if (requestedCount == 0) {
            allEntries.subList(start, totalMatches)
        } else {
            val end = (start.toLong() + requestedCount.toLong()).coerceAtMost(totalMatches.toLong()).toInt()
            allEntries.subList(start, end)
        }
        val didl = buildDidlLite(sliced)
        return buildSoapResponseEnvelope(
            serviceType = DlnaDeviceXml.CONTENT_DIRECTORY_SERVICE_TYPE,
            actionName = "Browse",
            orderedArgs = listOf(
                "Result" to didl,
                "NumberReturned" to sliced.size.toString(),
                "TotalMatches" to totalMatches.toString(),
                "UpdateID" to updateId,
            ),
        )
    }

    fun buildSoapResponseEnvelope(
        serviceType: String,
        actionName: String,
        orderedArgs: List<Pair<String, String>>,
    ): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8" standalone="yes"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        append("<s:Body>")
        append("""<u:${actionName}Response xmlns:u="$serviceType">""")
        for ((name, value) in orderedArgs) {
            append('<').append(name).append('>')
            append(DlnaDeviceXml.escapeXml(value))
            append("</").append(name).append('>')
        }
        append("</u:${actionName}Response>")
        append("</s:Body></s:Envelope>")
    }

    fun buildSoapFaultEnvelope(errorCode: Int, errorDescription: String): String = buildString {
        append("""<?xml version="1.0" encoding="utf-8"?>""")
        append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""")
        append("<s:Body><s:Fault>")
        append("<faultcode>s:Client</faultcode>")
        append("<faultstring>UPnPError</faultstring>")
        append("<detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\">")
        append("<errorCode>").append(errorCode).append("</errorCode>")
        append("<errorDescription>").append(DlnaDeviceXml.escapeXml(errorDescription)).append("</errorDescription>")
        append("</UPnPError></detail>")
        append("</s:Fault></s:Body></s:Envelope>")
    }

    fun parseBrowseResponse(soapXml: String): ParsedBrowseResponse {
        fun extractArg(tag: String): String? =
            Regex("""<(?:\w+:)?$tag[^>]*>([\s\S]*?)</(?:\w+:)?$tag>""", RegexOption.IGNORE_CASE)
                .find(soapXml)?.groupValues?.get(1)?.trim()

        val rawResult = extractArg("Result").orEmpty()
        val didl = unescapeXml(rawResult)
        val numberReturned = extractArg("NumberReturned")?.toIntOrNull() ?: 0
        val totalMatches = extractArg("TotalMatches")?.toIntOrNull() ?: numberReturned
        val updateId = extractArg("UpdateID").orEmpty().ifBlank { "1" }

        val items = mutableListOf<ParsedBrowseItem>()
        val containerRegex = Regex("""<container\b([^>]*)>([\s\S]*?)</container>""", RegexOption.IGNORE_CASE)
        for (m in containerRegex.findAll(didl)) {
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val id = attrValue(attrs, "id").orEmpty()
            val title = unescapeXml(innerTag(body, "dc:title") ?: innerTag(body, "title").orEmpty())
            val cls = unescapeXml(innerTag(body, "upnp:class").orEmpty().ifBlank { "object.container.storageFolder" })
            items += ParsedBrowseItem(
                objectId = id,
                title = title,
                isContainer = true,
                upnpClass = cls,
                resourceUrl = null,
                protocolInfo = null,
                sizeBytes = null,
            )
        }

        val itemRegex = Regex("""<item\b([^>]*)>([\s\S]*?)</item>""", RegexOption.IGNORE_CASE)
        for (m in itemRegex.findAll(didl)) {
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val id = attrValue(attrs, "id").orEmpty()
            val title = unescapeXml(innerTag(body, "dc:title") ?: innerTag(body, "title").orEmpty())
            val cls = unescapeXml(innerTag(body, "upnp:class").orEmpty().ifBlank { "object.item" })
            val resMatch = Regex("""<res\b([^>]*)>([\s\S]*?)</res>""", RegexOption.IGNORE_CASE).find(body)
            val resAttrs = resMatch?.groupValues?.get(1).orEmpty()
            val resUrl = resMatch?.groupValues?.get(2)?.trim()?.let(::unescapeXml)
            val proto = attrValue(resAttrs, "protocolInfo")?.let(::unescapeXml)
            val size = attrValue(resAttrs, "size")?.toLongOrNull()
            items += ParsedBrowseItem(
                objectId = id,
                title = title,
                isContainer = false,
                upnpClass = cls,
                resourceUrl = resUrl,
                protocolInfo = proto,
                sizeBytes = size,
            )
        }

        return ParsedBrowseResponse(
            items = items,
            numberReturned = numberReturned,
            totalMatches = totalMatches,
            updateId = updateId,
        )
    }

    fun stableObjectIdForPath(absolutePath: String): String {
        val cleaned = absolutePath.replace('\\', '/').trim('/')
        if (cleaned.isEmpty()) return "0"
        return URLEncoder.encode("/$cleaned", Charsets.UTF_8.name())
    }

    /**
     * Parses HTTP `Range: bytes=...` headers for single-range streaming requests.
     */
    fun parseByteRangeHeader(rangeHeader: String?, totalSize: Long): RangeParseResult {
        if (rangeHeader.isNullOrBlank()) return RangeParseResult.NoRange
        if (totalSize <= 0L) return RangeParseResult.Unsatisfiable(totalSize.coerceAtLeast(0L))

        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return RangeParseResult.Unsatisfiable(totalSize)
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return RangeParseResult.Unsatisfiable(totalSize)

        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()

        return when {
            startPart.isEmpty() && endPart.isNotEmpty() -> {
                val suffixLength = endPart.toLongOrNull() ?: return RangeParseResult.Unsatisfiable(totalSize)
                if (suffixLength <= 0L) return RangeParseResult.Unsatisfiable(totalSize)
                val start = (totalSize - suffixLength).coerceAtLeast(0L)
                RangeParseResult.Satisfiable(start = start, endInclusive = totalSize - 1L, totalSize = totalSize)
            }
            startPart.isNotEmpty() -> {
                val start = startPart.toLongOrNull() ?: return RangeParseResult.Unsatisfiable(totalSize)
                if (start < 0L || start >= totalSize) return RangeParseResult.Unsatisfiable(totalSize)
                val end = if (endPart.isEmpty()) {
                    totalSize - 1L
                } else {
                    val requestedEnd = endPart.toLongOrNull() ?: return RangeParseResult.Unsatisfiable(totalSize)
                    if (requestedEnd < start) return RangeParseResult.Unsatisfiable(totalSize)
                    requestedEnd.coerceAtMost(totalSize - 1L)
                }
                RangeParseResult.Satisfiable(start = start, endInclusive = end, totalSize = totalSize)
            }
            else -> RangeParseResult.Unsatisfiable(totalSize)
        }
    }

    private fun attrValue(attrs: String, name: String): String? =
        Regex("""\b$name\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE).find(attrs)?.groupValues?.get(1)

    private fun innerTag(body: String, tag: String): String? =
        Regex("""<$tag[^>]*>([\s\S]*?)</$tag>""", RegexOption.IGNORE_CASE).find(body)?.groupValues?.get(1)?.trim()

    fun unescapeXml(input: String): String =
        input
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#34;", "\"")
            .replace("&#39;", "'")
            .replace("&amp;", "&")
}
