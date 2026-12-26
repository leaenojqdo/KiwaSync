package com.example.core.dlna

import androidx.compose.runtime.Immutable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Immutable
data class DlnaProbeReport(
    val reachable: Boolean,
    val rootXmlUrl: String,
    val friendlyName: String? = null,
    val udn: String? = null,
    val hasContentDirectory: Boolean = false,
    val hasConnectionManager: Boolean = false,
    val rootItemCount: Int = 0,
    val rootTotalMatches: Int = 0,
    val inspectedMedia: List<MediaInspectionResult> = emptyList(),
    val error: String? = null,
    val checkedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Performs an on-demand, lazy diagnostic check against a live local `rclone serve dlna` instance:
 * 1. Fetches `/rootDesc.xml` and verifies UPnP device descriptor + services.
 * 2. Sends SOAP `Browse(ObjectID=0, StartingIndex=0, RequestedCount=25)` (NO recursive scan!).
 * 3. Inspects up to [maxMediaToInspect] returned media items via bounded byte-range reads.
 */
class DlnaDiagnosticProbe(
    private val mediaSniffer: DlnaMediaSniffer = DlnaMediaSniffer(),
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4000, TimeUnit.MILLISECONDS)
        .build(),
) {
    suspend fun probeServer(
        baseUrl: String,
        maxBrowseCount: Int = 25,
        maxMediaToInspect: Int = 8,
    ): DlnaProbeReport = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trimEnd('/')
        val rootXmlUrl = "$cleanBase/rootDesc.xml"
        try {
            val xmlReq = Request.Builder().url(rootXmlUrl).get().build()
            val xmlBody = httpClient.newCall(xmlReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext DlnaProbeReport(
                        reachable = false,
                        rootXmlUrl = rootXmlUrl,
                        error = "HTTP ${resp.code} al leer $rootXmlUrl",
                    )
                }
                resp.body?.string().orEmpty()
            }

            val device = DlnaDeviceXml.parseRootDescription(xmlBody)
            val browseEnvelope = DlnaSoapProtocol.buildBrowseRequestEnvelope(
                objectId = "0",
                browseFlag = "BrowseDirectChildren",
                startingIndex = 0,
                requestedCount = maxBrowseCount,
            )
            val soapReq = Request.Builder()
                .url("$cleanBase/ctl")
                .header("SOAPACTION", "\"${DlnaDeviceXml.CONTENT_DIRECTORY_SERVICE_TYPE}#Browse\"")
                .post(browseEnvelope.toRequestBody("""text/xml; charset="utf-8"""".toMediaType()))
                .build()

            val browseXml = httpClient.newCall(soapReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext DlnaProbeReport(
                        reachable = true,
                        rootXmlUrl = rootXmlUrl,
                        friendlyName = device.friendlyName,
                        udn = device.udn,
                        hasContentDirectory = device.hasContentDirectory,
                        hasConnectionManager = device.hasConnectionManager,
                        error = "rootDesc.xml OK, pero SOAP Browse devolvió HTTP ${resp.code}",
                    )
                }
                resp.body?.string().orEmpty()
            }

            val browse = DlnaSoapProtocol.parseBrowseResponse(browseXml)
            val mediaItems = browse.items
                .filter { !it.isContainer && !it.resourceUrl.isNullOrBlank() }
                .take(maxMediaToInspect)

            val inspected = mediaItems.map { item ->
                val mime = item.protocolInfo?.split(':')?.getOrNull(2)?.takeIf { it.isNotBlank() }
                mediaSniffer.inspectUrl(
                    url = item.resourceUrl!!,
                    fileName = item.title,
                    knownSizeBytes = item.sizeBytes,
                    advertisedMimeType = mime,
                )
            }

            DlnaProbeReport(
                reachable = true,
                rootXmlUrl = rootXmlUrl,
                friendlyName = device.friendlyName,
                udn = device.udn,
                hasContentDirectory = device.hasContentDirectory,
                hasConnectionManager = device.hasConnectionManager,
                rootItemCount = browse.numberReturned,
                rootTotalMatches = browse.totalMatches,
                inspectedMedia = inspected,
            )
        } catch (e: Exception) {
            DlnaProbeReport(
                reachable = false,
                rootXmlUrl = rootXmlUrl,
                error = e.message ?: "No se pudo conectar al servidor DLNA.",
            )
        }
    }
}
