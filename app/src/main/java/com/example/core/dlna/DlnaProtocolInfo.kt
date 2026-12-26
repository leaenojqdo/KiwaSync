package com.example.core.dlna

import androidx.compose.runtime.Immutable

enum class MediaCategory(val upnpClass: String) {
    VIDEO("object.item.videoItem"),
    AUDIO("object.item.audioItem"),
    IMAGE("object.item.imageItem"),
    SUBTITLE("object.item.textItem"),
    OTHER("object.item"),
}

enum class TvCompatibilityStatus(val label: String) {
    COMPATIBLE("Compatible"),
    MAY_FAIL("Puede fallar en algunos TV"),
    LIKELY_INCOMPATIBLE("Probablemente incompatible"),
    UNKNOWN("Sin verificar"),
}

/**
 * Result of inspecting a media file container via bounded byte-range reads.
 * Any field that could not be verified from actual container headers remains `null` —
 * KiwaSync never fabricates codecs or DLNA profiles from file extensions alone.
 */
@Immutable
data class MediaInspectionResult(
    val url: String = "",
    val fileName: String = "",
    val mimeType: String,
    val containerFormat: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val bitrateBps: Long? = null,
    val headerVerified: Boolean = false,
    val dlnaProfile: String? = null,
    val protocolInfo: String,
    val compatibilityStatus: TvCompatibilityStatus = TvCompatibilityStatus.UNKNOWN,
    val compatibilityNote: String = "No se pudo verificar el códec sin descargar el vídeo.",
    val inspectedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Extension point for future per-TV compatibility profiles (e.g. Samsung Tizen, LG webOS, Android TV).
 */
interface DlnaCompatibilityProfile {
    val profileId: String
    val displayName: String

    fun evaluate(
        mimeType: String,
        containerFormat: String?,
        videoCodec: String?,
        audioCodec: String?,
        headerVerified: Boolean,
    ): Pair<TvCompatibilityStatus, String>
}

/**
 * Extension point for future optional transcoding backends.
 * KiwaSync currently ships direct-play only to respect low-power ARM64 devices (e.g. Moto E32).
 */
interface DlnaTranscodeCapability {
    val isTranscodingSupported: Boolean
    val description: String
}

object DirectPlayOnlyCapability : DlnaTranscodeCapability {
    override val isTranscodingSupported: Boolean = false
    override val description: String =
        "Solo reproducción directa (sin transcodificación) para ahorrar CPU y batería."
}

/**
 * Conservative smart-TV baseline profile. Flags HEVC, AV1, VP9, DTS, E-AC-3, FLAC, Opus,
 * and unverified containers honestly instead of promising universal playback.
 */
object GenericSmartTvProfile : DlnaCompatibilityProfile {
    override val profileId: String = "generic_smart_tv_v1"
    override val displayName: String = "Smart TV genérico (direct play)"

    override fun evaluate(
        mimeType: String,
        containerFormat: String?,
        videoCodec: String?,
        audioCodec: String?,
        headerVerified: Boolean,
    ): Pair<TvCompatibilityStatus, String> {
        if (mimeType.startsWith("image/")) {
            return when (mimeType) {
                "image/jpeg", "image/png" -> TvCompatibilityStatus.COMPATIBLE to "Formato de imagen ampliamente compatible."
                else -> TvCompatibilityStatus.MAY_FAIL to "Algunos televisores solo aceptan JPEG y PNG."
            }
        }
        if (!headerVerified || (videoCodec == null && audioCodec == null)) {
            return when (mimeType) {
                "video/x-matroska", "video/avi", "video/x-msvideo", "video/webm" ->
                    TvCompatibilityStatus.UNKNOWN to "Contenedor detectado por extensión; códec no verificado (puede variar según el TV)."
                else ->
                    TvCompatibilityStatus.UNKNOWN to "Códec no verificado; se anuncia perfil DLNA genérico."
            }
        }

        val warnings = mutableListOf<String>()
        var likelyIncompatible = false

        when (videoCodec?.uppercase()) {
            "AV1" -> {
                likelyIncompatible = true
                warnings += "AV1 no es compatible en muchos TV antiguos o de gama media"
            }
            "HEVC", "H.265" -> {
                warnings += "HEVC/H.265 requiere decodificador moderno en el TV"
            }
            "VP9" -> {
                warnings += "VP9 tiene soporte desigual por DLNA en Smart TV"
            }
        }

        when (audioCodec?.uppercase()) {
            "DTS" -> {
                likelyIncompatible = true
                warnings += "DTS suele no reproducirse o sonar mudo en muchos TV modernos"
            }
            "E-AC-3", "EAC3", "AC-3", "AC3" -> {
                warnings += "Audio Dolby (${audioCodec.uppercase()}) depende de licencias del TV"
            }
            "OPUS" -> {
                warnings += "Opus suele fallar en reproductores DLNA integrados"
            }
            "FLAC" -> {
                warnings += "FLAC puede no ser compatible en todos los televisores"
            }
        }

        if (containerFormat.equals("AVI", ignoreCase = true) && videoCodec.equals("HEVC", ignoreCase = true)) {
            likelyIncompatible = true
            warnings += "HEVC dentro de AVI rara vez se reproduce en TV"
        }

        return when {
            likelyIncompatible ->
                TvCompatibilityStatus.LIKELY_INCOMPATIBLE to warnings.joinToString(". ")
            warnings.isNotEmpty() ->
                TvCompatibilityStatus.MAY_FAIL to warnings.joinToString(". ")
            else ->
                TvCompatibilityStatus.COMPATIBLE to buildString {
                    append("Direct play verificado")
                    if (!containerFormat.isNullOrBlank()) append(" ($containerFormat")
                    val parts = listOfNotNull(videoCodec, audioCodec)
                    if (parts.isNotEmpty()) {
                        append(if (!containerFormat.isNullOrBlank()) ": " else " (")
                        append(parts.joinToString(" + "))
                        append(")")
                    } else if (!containerFormat.isNullOrBlank()) {
                        append(")")
                    }
                    append(".")
                }
        }
    }
}

object DlnaProtocolInfo {
    const val DLNA_FLAGS_STREAMING = "DLNA.ORG_FLAGS=01700000000000000000000000000000"

    /**
     * Clean, properly colon-delimited ConnectionManager `Source` ProtocolInfo list.
     * Note: fixes the missing colons present in upstream rclone `cmd/serve/dlna/cms.go`
     * (e.g., `audio/x-ms-wma`, `image/jpeg`, `image/png`, `image/gif`, `image/tiff`).
     */
    const val DEFAULT_PROTOCOL_INFO_CSV: String =
        "http-get:*:video/mp4:*," +
            "http-get:*:video/x-matroska:*," +
            "http-get:*:video/mpeg:*," +
            "http-get:*:video/mp2t:*," +
            "http-get:*:video/vnd.dlna.mpeg-tts:*," +
            "http-get:*:video/x-msvideo:*," +
            "http-get:*:video/avi:*," +
            "http-get:*:video/webm:*," +
            "http-get:*:video/x-ms-wmv:*," +
            "http-get:*:audio/mpeg:*," +
            "http-get:*:audio/mp4:*," +
            "http-get:*:audio/aac:*," +
            "http-get:*:audio/ac3:*," +
            "http-get:*:audio/eac3:*," +
            "http-get:*:audio/flac:*," +
            "http-get:*:audio/opus:*," +
            "http-get:*:audio/ogg:*," +
            "http-get:*:audio/x-ms-wma:*," +
            "http-get:*:audio/wav:*," +
            "http-get:*:audio/L16:*," +
            "http-get:*:image/jpeg:*," +
            "http-get:*:image/png:*," +
            "http-get:*:image/gif:*," +
            "http-get:*:image/tiff:*"

    fun mimeTypeForFileName(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "ts", "m2ts", "mts" -> "video/mp2t"
            "mpg", "mpeg" -> "video/mpeg"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "wmv" -> "video/x-ms-wmv"
            "flv" -> "video/x-flv"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "ac3" -> "audio/ac3"
            "eac3" -> "audio/eac3"
            "dts" -> "audio/vnd.dts"
            "flac" -> "audio/flac"
            "opus" -> "audio/opus"
            "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "wma" -> "audio/x-ms-wma"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "tif", "tiff" -> "image/tiff"
            "webp" -> "image/webp"
            "srt" -> "application/x-subrip"
            "vtt" -> "text/vtt"
            "ass", "ssa" -> "text/x-ssa"
            else -> "application/octet-stream"
        }
    }

    fun categoryForMimeType(mimeType: String): MediaCategory = when {
        mimeType.startsWith("video/") -> MediaCategory.VIDEO
        mimeType.startsWith("audio/") -> MediaCategory.AUDIO
        mimeType.startsWith("image/") -> MediaCategory.IMAGE
        mimeType == "application/x-subrip" || mimeType == "text/vtt" || mimeType == "text/x-ssa" -> MediaCategory.SUBTITLE
        else -> MediaCategory.OTHER
    }

    /**
     * Returns a `DLNA.ORG_PN` profile name ONLY when container + codec were actually verified
     * from file headers (never guessed solely from filename extension).
     */
    fun verifiedDlnaProfile(
        mimeType: String,
        containerFormat: String?,
        videoCodec: String?,
        audioCodec: String?,
        width: Int?,
        height: Int?,
        headerVerified: Boolean,
    ): String? {
        if (!headerVerified) return null
        val v = videoCodec?.uppercase()
        val a = audioCodec?.uppercase()
        val c = containerFormat?.uppercase()
        val isHd = (width ?: 0) >= 1280 || (height ?: 0) >= 720
        return when {
            c == "MP4" && v == "H.264" && (a == null || a == "AAC") ->
                if (isHd) "AVC_MP4_HP_HD_AAC" else "AVC_MP4_MP_SD_AAC_MULT5"
            c == "MKV" && v == "H.264" && (a == null || a == "AAC" || a == "AC3") ->
                "AVC_MKV_MP_HD_AC3"
            c == "MPEG-TS" && v == "H.264" && (a == null || a == "AAC" || a == "AC3") ->
                "AVC_TS_MP_HD_AAC_MULT5"
            mimeType == "audio/mpeg" && a == "MP3" -> "MP3"
            mimeType == "image/jpeg" -> "JPEG_LRG"
            mimeType == "image/png" -> "PNG_LRG"
            else -> null
        }
    }

    /**
     * Formats `http-get:*:<mime>:<dlnaFeatures>`.
     * Omits `DLNA.ORG_PN` when the profile could not be verified from real headers.
     */
    fun buildProtocolInfo(
        mimeType: String,
        dlnaProfile: String? = null,
        supportByteRange: Boolean = true,
    ): String {
        val opFlags = if (supportByteRange) "DLNA.ORG_OP=01" else "DLNA.ORG_OP=00"
        val ciFlag = "DLNA.ORG_CI=0"
        val fourthField = buildString {
            if (!dlnaProfile.isNullOrBlank()) {
                append("DLNA.ORG_PN=")
                append(dlnaProfile)
                append(';')
            }
            append(opFlags)
            append(';')
            append(ciFlag)
            append(';')
            append(DLNA_FLAGS_STREAMING)
        }
        return "http-get:*:$mimeType:$fourthField"
    }

    fun formatDurationForDidl(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        val millis = (durationMs % 1000L).coerceAtLeast(0L)
        return "%d:%02d:%02d.%03d".format(java.util.Locale.US, hours, minutes, seconds, millis)
    }

    fun formatDurationHuman(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0) {
            "%d:%02d:%02d".format(java.util.Locale.US, hours, minutes, seconds)
        } else {
            "%d:%02d".format(java.util.Locale.US, minutes, seconds)
        }
    }
}
