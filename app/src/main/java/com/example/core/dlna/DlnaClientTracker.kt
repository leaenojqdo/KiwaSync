package com.example.core.dlna

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@Immutable
data class ObservedDlnaClient(
    val ipAddress: String,
    val lastMethod: String,
    val lastAction: String,
    val lastPath: String,
    val requestCount: Int,
    val lastSeenAtMs: Long,
)

/**
 * Bounded in-memory tracker (max 32 devices, zero DB/disk churn for Moto E32) that observes
 * real DLNA client activity emitted by `rclone`'s official `cmd/serve/dlna` request logger:
 * `<path> <ip:port> <METHOD> <STATUS> <SOAPACTION>`.
 *
 * Note: upstream `cmd/serve/dlna` does not include `User-Agent` in default info logs unless
 * `log_trace` is enabled, so we report only genuinely observed IP, method, SOAP action, and path.
 */
class DlnaClientTracker(
    private val maxClients: Int = 32,
) {
    private val lock = Any()
    private val byIp = LinkedHashMap<String, ObservedDlnaClient>(maxClients, 0.75f, true)

    private val _clients = MutableStateFlow<List<ObservedDlnaClient>>(emptyList())
    val clients: StateFlow<List<ObservedDlnaClient>> = _clients.asStateFlow()

    // Matches upstream rclone dlna_util.go#logRequest format:
    // "192.168.1.40:54321 POST 200 \"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\""
    private val logLineRegex = Regex(
        """(\d{1,3}(?:\.\d{1,3}){3}):\d+\s+(GET|HEAD|POST|SUBSCRIBE|UNSUBSCRIBE)\s+(\d{3})(?:\s+"?([^"\s]*)"?)?""",
    )

    fun observeEngineLog(message: String, nowMs: Long = System.currentTimeMillis()) {
        if (!message.contains("/ctl") && !message.contains("/rootDesc.xml") &&
            !message.contains("/r/") && !message.contains("SOAP", ignoreCase = true) &&
            !message.contains("ContentDirectory") && !message.contains("ConnectionManager") &&
            !message.contains("POST ") && !message.contains("GET ") && !message.contains("HEAD ")
        ) {
            return
        }
        val match = logLineRegex.find(message) ?: return
        val ip = match.groupValues[1]
        val method = match.groupValues[2]
        val rawAction = match.groupValues.getOrNull(4).orEmpty()
        val parsedAction = DlnaSoapProtocol.parseSoapActionHeader(rawAction)?.actionName
            ?: rawAction.substringAfter('#', "").ifBlank { method }
        val path = when {
            message.contains("/rootDesc.xml") -> "/rootDesc.xml"
            message.contains("/ctl") -> "/ctl"
            message.contains("/r/") -> "/r/" + message.substringAfter("/r/").substringBefore(' ').take(48)
            else -> "/"
        }

        synchronized(lock) {
            val prev = byIp[ip]
            val updated = ObservedDlnaClient(
                ipAddress = ip,
                lastMethod = method,
                lastAction = parsedAction,
                lastPath = path,
                requestCount = (prev?.requestCount ?: 0) + 1,
                lastSeenAtMs = nowMs,
            )
            byIp[ip] = updated
            while (byIp.size > maxClients) {
                val eldestKey = byIp.entries.firstOrNull()?.key ?: break
                byIp.remove(eldestKey)
            }
            _clients.value = byIp.values.sortedByDescending { it.lastSeenAtMs }
        }
    }

    fun clear() {
        synchronized(lock) {
            byIp.clear()
            _clients.value = emptyList()
        }
    }
}
