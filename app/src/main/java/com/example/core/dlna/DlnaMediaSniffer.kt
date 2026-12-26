package com.example.core.dlna

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Lightweight, zero-native-dependency media container header sniffer for DLNA compatibility.
 *
 * Design guarantees for modest devices (Moto E32 / Android 11):
 * - NEVER downloads whole media files into RAM or disk.
 * - Reads ONLY bounded HTTP byte ranges (default cap: 128 KiB head + optional 64 KiB tail for MP4 `moov`).
 * - Bounded in-memory LRU cache (128 entries max).
 * - Reports honestly when codec/duration/resolution cannot be determined from the header.
 */
class DlnaMediaSniffer(
    private val profile: DlnaCompatibilityProfile = GenericSmartTvProfile,
    maxCacheEntries: Int = 128,
    private val headReadBytes: Int = 128 * 1024,
    private val tailReadBytes: Int = 64 * 1024,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(3500, TimeUnit.MILLISECONDS)
        .build(),
) {
    private val cache: MutableMap<String, MediaInspectionResult> = Collections.synchronizedMap(
        object : LinkedHashMap<String, MediaInspectionResult>(maxCacheEntries, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaInspectionResult>?): Boolean =
                size > maxCacheEntries
        },
    )

    fun clearCache() {
        cache.clear()
    }

    suspend fun inspectUrl(
        url: String,
        fileName: String,
        knownSizeBytes: Long? = null,
        advertisedMimeType: String? = null,
    ): MediaInspectionResult = withContext(Dispatchers.IO) {
        val cacheKey = "$url|${knownSizeBytes ?: -1L}"
        cache[cacheKey]?.let { return@withContext it }

        val mimeType = advertisedMimeType?.takeIf { it.isNotBlank() && it != "application/octet-stream" }
            ?: DlnaProtocolInfo.mimeTypeForFileName(fileName)

        if (!mimeType.startsWith("video/") && !mimeType.startsWith("audio/")) {
            val (status, note) = profile.evaluate(mimeType, null, null, null, headerVerified = false)
            return@withContext MediaInspectionResult(
                url = url,
                fileName = fileName,
                mimeType = mimeType,
                protocolInfo = DlnaProtocolInfo.buildProtocolInfo(mimeType, dlnaProfile = null),
                compatibilityStatus = status,
                compatibilityNote = note,
            ).also { cache[cacheKey] = it }
        }

        val head = fetchByteRange(url, 0L, (headReadBytes - 1).toLong())
        if (head == null || head.isEmpty()) {
            val (status, note) = profile.evaluate(mimeType, null, null, null, headerVerified = false)
            return@withContext MediaInspectionResult(
                url = url,
                fileName = fileName,
                mimeType = mimeType,
                protocolInfo = DlnaProtocolInfo.buildProtocolInfo(mimeType, dlnaProfile = null),
                compatibilityStatus = status,
                compatibilityNote = note,
            )
        }

        var parsed = inspectHeaderBytes(head, fileName, mimeType)
        // If MP4 has moov at the end of the file, fetch a single bounded tail range.
        if (parsed.containerFormat == "MP4" && parsed.videoCodec == null && parsed.audioCodec == null &&
            knownSizeBytes != null && knownSizeBytes > headReadBytes.toLong()
        ) {
            val tailStart = (knownSizeBytes - tailReadBytes.toLong()).coerceAtLeast(0L)
            val tail = fetchByteRange(url, tailStart, knownSizeBytes - 1L)
            if (tail != null && tail.isNotEmpty()) {
                val tailParsed = inspectHeaderBytes(tail, fileName, mimeType)
                if (tailParsed.headerVerified) {
                    parsed = tailParsed
                }
            }
        }

        parsed.copy(url = url, fileName = fileName).also { cache[cacheKey] = it }
    }

    /**
     * Pure byte-array parser (directly unit-testable without network sockets).
     */
    fun inspectHeaderBytes(
        bytes: ByteArray,
        fileName: String,
        mimeType: String = DlnaProtocolInfo.mimeTypeForFileName(fileName),
    ): MediaInspectionResult {
        val info = when {
            isMp4Header(bytes) -> parseMp4(bytes)
            isEbmlHeader(bytes) -> parseMkv(bytes)
            isAviHeader(bytes) -> parseAvi(bytes)
            isMpegTsHeader(bytes) -> parseMpegTs(bytes)
            else -> ParsedContainerInfo()
        }

        val effectiveMime = info.detectedMimeType ?: mimeType
        val verified = info.videoCodec != null || info.audioCodec != null
        val dlnaProfile = DlnaProtocolInfo.verifiedDlnaProfile(
            mimeType = effectiveMime,
            containerFormat = info.containerFormat,
            videoCodec = info.videoCodec,
            audioCodec = info.audioCodec,
            width = info.width,
            height = info.height,
            headerVerified = verified,
        )
        val (compat, note) = profile.evaluate(
            mimeType = effectiveMime,
            containerFormat = info.containerFormat,
            videoCodec = info.videoCodec,
            audioCodec = info.audioCodec,
            headerVerified = verified,
        )

        return MediaInspectionResult(
            fileName = fileName,
            mimeType = effectiveMime,
            containerFormat = info.containerFormat,
            videoCodec = info.videoCodec,
            audioCodec = info.audioCodec,
            width = info.width,
            height = info.height,
            durationMs = info.durationMs,
            headerVerified = verified,
            dlnaProfile = dlnaProfile,
            protocolInfo = DlnaProtocolInfo.buildProtocolInfo(effectiveMime, dlnaProfile = dlnaProfile),
            compatibilityStatus = compat,
            compatibilityNote = note,
        )
    }

    private fun fetchByteRange(url: String, start: Long, endInclusive: Long): ByteArray? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=$start-$endInclusive")
            .get()
            .build()
        httpClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful && resp.code != 206) return null
            val body = resp.body ?: return null
            val maxBytes = ((endInclusive - start) + 1L).coerceIn(1L, 256L * 1024L).toInt()
            val stream = body.byteStream()
            val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
            val buf = ByteArray(8192)
            var remaining = maxBytes
            while (remaining > 0) {
                val read = stream.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
            out.toByteArray()
        }
    }.getOrNull()

    private data class ParsedContainerInfo(
        val containerFormat: String? = null,
        val detectedMimeType: String? = null,
        val videoCodec: String? = null,
        val audioCodec: String? = null,
        val width: Int? = null,
        val height: Int? = null,
        val durationMs: Long? = null,
    )

    // --- MP4 / ISO BMFF ---
    private fun isMp4Header(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val fourCc = ascii(b, 4, 4)
        return fourCc == "ftyp" || fourCc == "moov" || fourCc == "mdat" || fourCc == "free"
    }

    private fun parseMp4(b: ByteArray): ParsedContainerInfo {
        var videoCodec: String? = null
        var audioCodec: String? = null
        var width: Int? = null
        var height: Int? = null
        var durationMs: Long? = null

        val bb = ByteBuffer.wrap(b).order(ByteOrder.BIG_ENDIAN)
        fun scanBoxes(start: Int, end: Int) {
            var pos = start
            while (pos + 8 <= end) {
                val boxSize = bb.getInt(pos).toLong() and 0xFFFFFFFFL
                val type = ascii(b, pos + 4, 4)
                val headerSize = if (boxSize == 1L && pos + 16 <= end) 16 else 8
                val fullSize = when {
                    boxSize == 0L -> (end - pos).toLong()
                    boxSize == 1L && pos + 16 <= end -> bb.getLong(pos + 8)
                    else -> boxSize
                }
                if (fullSize < headerSize || pos + fullSize > end) break
                val boxEnd = (pos + fullSize).toInt()
                val payloadStart = pos + headerSize

                when (type) {
                    "moov", "trak", "mdia", "minf", "stbl" -> scanBoxes(payloadStart, boxEnd)
                    "mvhd" -> if (durationMs == null && payloadStart + 20 <= boxEnd) {
                        val version = b[payloadStart].toInt() and 0xFF
                        if (version == 0 && payloadStart + 20 <= boxEnd) {
                            val timescale = bb.getInt(payloadStart + 12).toLong() and 0xFFFFFFFFL
                            val dur = bb.getInt(payloadStart + 16).toLong() and 0xFFFFFFFFL
                            if (timescale > 0) durationMs = (dur * 1000L) / timescale
                        } else if (version == 1 && payloadStart + 32 <= boxEnd) {
                            val timescale = bb.getInt(payloadStart + 20).toLong() and 0xFFFFFFFFL
                            val dur = bb.getLong(payloadStart + 24)
                            if (timescale > 0 && dur >= 0) durationMs = (dur * 1000L) / timescale
                        }
                    }
                    "tkhd" -> if (payloadStart + 84 <= boxEnd) {
                        val version = b[payloadStart].toInt() and 0xFF
                        val wOffset = if (version == 1) payloadStart + 88 else payloadStart + 76
                        if (wOffset + 8 <= boxEnd) {
                            val w = (bb.getInt(wOffset) ushr 16) and 0xFFFF
                            val h = (bb.getInt(wOffset + 4) ushr 16) and 0xFFFF
                            if (w > 0 && h > 0 && width == null) {
                                width = w
                                height = h
                            }
                        }
                    }
                    "stsd" -> if (payloadStart + 16 <= boxEnd) {
                        var entryPos = payloadStart + 8
                        while (entryPos + 8 <= boxEnd) {
                            val entrySize = bb.getInt(entryPos).toLong() and 0xFFFFFFFFL
                            val codecTag = ascii(b, entryPos + 4, 4)
                            if (entrySize < 8 || entryPos + entrySize > boxEnd) break
                            when (codecTag) {
                                "avc1", "avc3" -> if (videoCodec == null) videoCodec = "H.264"
                                "hev1", "hvc1" -> if (videoCodec == null) videoCodec = "HEVC"
                                "vp09" -> if (videoCodec == null) videoCodec = "VP9"
                                "av01" -> if (videoCodec == null) videoCodec = "AV1"
                                "mp4v" -> if (videoCodec == null) videoCodec = "MPEG-4"
                                "mp4a" -> if (audioCodec == null) audioCodec = "AAC"
                                "ac-3" -> if (audioCodec == null) audioCodec = "AC-3"
                                "ec-3" -> if (audioCodec == null) audioCodec = "E-AC-3"
                                "Opus" -> if (audioCodec == null) audioCodec = "Opus"
                                "fLaC" -> if (audioCodec == null) audioCodec = "FLAC"
                            }
                            entryPos += entrySize.toInt()
                        }
                    }
                }
                pos = boxEnd
            }
        }
        scanBoxes(0, b.size)

        // Fallback scan for codec FourCC tokens inside bounded tail buffers where box root starts mid-box.
        if (videoCodec == null || audioCodec == null) {
            if (videoCodec == null) {
                videoCodec = findAnyToken(b, listOf("avc1", "avc3" to "H.264", "hvc1" to "HEVC", "hev1" to "HEVC", "vp09" to "VP9", "av01" to "AV1"))
            }
            if (audioCodec == null) {
                audioCodec = findAnyToken(b, listOf("mp4a" to "AAC", "ec-3" to "E-AC-3", "ac-3" to "AC-3", "Opus" to "Opus", "fLaC" to "FLAC"))
            }
        }
        return ParsedContainerInfo(
            containerFormat = "MP4",
            detectedMimeType = "video/mp4",
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            width = width,
            height = height,
            durationMs = durationMs,
        )
    }

    // --- MKV / WebM (EBML) ---
    private fun isEbmlHeader(b: ByteArray): Boolean =
        b.size >= 4 &&
            (b[0].toInt() and 0xFF) == 0x1A &&
            (b[1].toInt() and 0xFF) == 0x45 &&
            (b[2].toInt() and 0xFF) == 0xDF &&
            (b[3].toInt() and 0xFF) == 0xA3

    private fun parseMkv(b: ByteArray): ParsedContainerInfo {
        val text = String(b, Charsets.ISO_8859_1)
        val isWebm = text.contains("webm", ignoreCase = true)
        val videoCodec = when {
            text.contains("V_MPEGH/ISO/HEVC") -> "HEVC"
            text.contains("V_MPEG4/ISO/AVC") -> "H.264"
            text.contains("V_AV1") -> "AV1"
            text.contains("V_VP9") -> "VP9"
            text.contains("V_VP8") -> "VP8"
            text.contains("V_MPEG2") -> "MPEG-2"
            text.contains("V_MPEG4/ISO/ASP") -> "MPEG-4"
            else -> null
        }
        val audioCodec = when {
            text.contains("A_DTS") -> "DTS"
            text.contains("A_EAC3") -> "E-AC-3"
            text.contains("A_AC3") -> "AC-3"
            text.contains("A_AAC") -> "AAC"
            text.contains("A_OPUS") -> "Opus"
            text.contains("A_FLAC") -> "FLAC"
            text.contains("A_MPEG/L3") -> "MP3"
            text.contains("A_VORBIS") -> "Vorbis"
            else -> null
        }
        val width = findEbmlUint(b, 0xB0)
        val height = findEbmlUint(b, 0xBA)
        return ParsedContainerInfo(
            containerFormat = if (isWebm) "WebM" else "MKV",
            detectedMimeType = if (isWebm) "video/webm" else "video/x-matroska",
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            width = width?.takeIf { it in 16..16384 },
            height = height?.takeIf { it in 16..16384 },
        )
    }

    private fun findEbmlUint(b: ByteArray, elementIdByte: Int): Int? {
        for (i in 0 until b.size - 4) {
            if ((b[i].toInt() and 0xFF) == elementIdByte) {
                val lenByte = b[i + 1].toInt() and 0xFF
                if (lenByte == 0x82 && i + 4 <= b.size) {
                    return ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
                }
            }
        }
        return null
    }

    // --- AVI (RIFF) ---
    private fun isAviHeader(b: ByteArray): Boolean =
        b.size >= 12 && ascii(b, 0, 4) == "RIFF" && ascii(b, 8, 4) == "AVI "

    private fun parseAvi(b: ByteArray): ParsedContainerInfo {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var width: Int? = null
        var height: Int? = null
        var durationMs: Long? = null
        val avihIdx = indexOfAscii(b, "avih")
        if (avihIdx >= 0 && avihIdx + 48 <= b.size) {
            val usecPerFrame = bb.getInt(avihIdx + 8).toLong() and 0xFFFFFFFFL
            val totalFrames = bb.getInt(avihIdx + 24).toLong() and 0xFFFFFFFFL
            width = bb.getInt(avihIdx + 40).takeIf { it in 16..16384 }
            height = bb.getInt(avihIdx + 44).takeIf { it in 16..16384 }
            if (usecPerFrame > 0 && totalFrames > 0) {
                durationMs = (usecPerFrame * totalFrames) / 1000L
            }
        }
        val text = String(b, Charsets.ISO_8859_1).uppercase()
        val videoCodec = when {
            text.contains("HEVC") || text.contains("H265") -> "HEVC"
            text.contains("H264") || text.contains("X264") -> "H.264"
            text.contains("XVID") || text.contains("DIVX") || text.contains("DX50") -> "MPEG-4"
            text.contains("MJPG") -> "MJPEG"
            else -> null
        }
        val audioCodec = parseAviAudioTag(b)
        return ParsedContainerInfo(
            containerFormat = "AVI",
            detectedMimeType = "video/x-msvideo",
            videoCodec = videoCodec,
            audioCodec = audioCodec,
            width = width,
            height = height,
            durationMs = durationMs,
        )
    }

    private fun parseAviAudioTag(b: ByteArray): String? {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var searchFrom = 0
        while (searchFrom < b.size - 16) {
            val idx = indexOfAscii(b, "auds", searchFrom)
            if (idx < 0) break
            val strfIdx = indexOfAscii(b, "strf", idx)
            if (strfIdx in (idx + 4) until (b.size - 10)) {
                val formatTag = bb.getShort(strfIdx + 8).toInt() and 0xFFFF
                return when (formatTag) {
                    0x0055 -> "MP3"
                    0x2000 -> "AC-3"
                    0x2001 -> "DTS"
                    0x00FF -> "AAC"
                    0x0001 -> "PCM"
                    else -> null
                }
            }
            searchFrom = idx + 4
        }
        return null
    }

    // --- MPEG-TS ---
    private fun isMpegTsHeader(b: ByteArray): Boolean {
        if (b.size >= 377 && (b[0].toInt() and 0xFF) == 0x47 && (b[188].toInt() and 0xFF) == 0x47 && (b[376].toInt() and 0xFF) == 0x47) {
            return true
        }
        return b.size >= 389 && (b[4].toInt() and 0xFF) == 0x47 && (b[196].toInt() and 0xFF) == 0x47
    }

    private fun parseMpegTs(b: ByteArray): ParsedContainerInfo {
        val stride = if ((b[0].toInt() and 0xFF) == 0x47) 188 else 192
        val syncOffset = if (stride == 188) 0 else 4
        var pmtPid: Int? = null
        var videoCodec: String? = null
        var audioCodec: String? = null

        var pos = syncOffset
        while (pos + 188 <= b.size) {
            if ((b[pos].toInt() and 0xFF) != 0x47) {
                pos += stride
                continue
            }
            val pusi = (b[pos + 1].toInt() and 0x40) != 0
            val pid = ((b[pos + 1].toInt() and 0x1F) shl 8) or (b[pos + 2].toInt() and 0xFF)
            val adaptationControl = (b[pos + 3].toInt() and 0x30) ushr 4
            var payloadStart = pos + 4
            if (adaptationControl == 2) {
                pos += stride
                continue
            }
            if (adaptationControl == 3) {
                val adaptLen = b[payloadStart].toInt() and 0xFF
                payloadStart += 1 + adaptLen
            }
            if (payloadStart >= pos + 188) {
                pos += stride
                continue
            }
            if (pusi) {
                val pointer = b[payloadStart].toInt() and 0xFF
                val tableStart = payloadStart + 1 + pointer
                if (pid == 0x0000 && tableStart + 12 <= pos + 188 && (b[tableStart].toInt() and 0xFF) == 0x00) {
                    val sectionLen = ((b[tableStart + 1].toInt() and 0x0F) shl 8) or (b[tableStart + 2].toInt() and 0xFF)
                    val end = minOf(pos + 188, tableStart + 3 + sectionLen - 4)
                    var p = tableStart + 8
                    while (p + 4 <= end) {
                        val progNum = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
                        val candidatePid = ((b[p + 2].toInt() and 0x1F) shl 8) or (b[p + 3].toInt() and 0xFF)
                        if (progNum != 0) {
                            pmtPid = candidatePid
                            break
                        }
                        p += 4
                    }
                } else if (pmtPid != null && pid == pmtPid && tableStart + 12 <= pos + 188 && (b[tableStart].toInt() and 0xFF) == 0x02) {
                    val sectionLen = ((b[tableStart + 1].toInt() and 0x0F) shl 8) or (b[tableStart + 2].toInt() and 0xFF)
                    val progInfoLen = ((b[tableStart + 10].toInt() and 0x0F) shl 8) or (b[tableStart + 11].toInt() and 0xFF)
                    val end = minOf(pos + 188, tableStart + 3 + sectionLen - 4)
                    var p = tableStart + 12 + progInfoLen
                    while (p + 5 <= end) {
                        val streamType = b[p].toInt() and 0xFF
                        val esInfoLen = ((b[p + 3].toInt() and 0x0F) shl 8) or (b[p + 4].toInt() and 0xFF)
                        when (streamType) {
                            0x1B -> if (videoCodec == null) videoCodec = "H.264"
                            0x24 -> if (videoCodec == null) videoCodec = "HEVC"
                            0x02 -> if (videoCodec == null) videoCodec = "MPEG-2"
                            0x0F, 0x11 -> if (audioCodec == null) audioCodec = "AAC"
                            0x81 -> if (audioCodec == null) audioCodec = "AC-3"
                            0x87 -> if (audioCodec == null) audioCodec = "E-AC-3"
                            0x82, 0x86 -> if (audioCodec == null) audioCodec = "DTS"
                            0x03, 0x04 -> if (audioCodec == null) audioCodec = "MP3"
                        }
                        p += 5 + esInfoLen
                    }
                    break
                }
            }
            pos += stride
        }

        return ParsedContainerInfo(
            containerFormat = "MPEG-TS",
            detectedMimeType = "video/mp2t",
            videoCodec = videoCodec,
            audioCodec = audioCodec,
        )
    }

    private fun ascii(b: ByteArray, offset: Int, length: Int): String =
        if (offset < 0 || offset + length > b.size) "" else String(b, offset, length, Charsets.ISO_8859_1)

    private fun indexOfAscii(b: ByteArray, token: String, fromIndex: Int = 0): Int {
        val needle = token.toByteArray(Charsets.ISO_8859_1)
        if (needle.isEmpty() || b.size < needle.size) return -1
        for (i in fromIndex..b.size - needle.size) {
            var match = true
            for (j in needle.indices) {
                if (b[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
        }
        return -1
    }

    @Suppress("UNCHECKED_CAST")
    private fun findAnyToken(b: ByteArray, tokens: List<Any>): String? {
        for (t in tokens) {
            val pair = when (t) {
                is Pair<*, *> -> t.first as String to t.second as String
                is String -> t to "H.264"
                else -> continue
            }
            if (indexOfAscii(b, pair.first) >= 0) return pair.second
        }
        return null
    }
}
