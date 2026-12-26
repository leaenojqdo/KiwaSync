package com.example.feature.remotes

import androidx.compose.runtime.Immutable
import com.example.engine.RcloneProvider
import com.example.engine.RcloneProviderOption
import com.example.engine.RcloneRpcException
import java.net.URI

/**
 * Evidence-based health state for a configured rclone remote.
 * Network, permission, config, and service errors are never lumped into [AUTH_EXPIRED].
 */
enum class RemoteHealthStatus(val label: String) {
    UNKNOWN("Sin probar"),
    CONNECTED("Conectado"),
    AUTH_EXPIRED("Auth caducada"),
    PERMISSION_DENIED("Sin permisos"),
    NETWORK_ERROR("Error de red"),
    CONFIG_ERROR("Error de config."),
    UNAVAILABLE("No disponible"),
}

/**
 * Strict classifier that maps rclone RC errors and HTTP status signals to [RemoteHealthStatus].
 */
object RemoteErrorClassifier {

    private val authExpiredMarkers = listOf(
        "invalid_grant",
        "token has been expired or revoked",
        "token expired",
        "expired token",
        "oauth2: token",
        "cannot fetch token",
        "failed to refresh token",
        "refresh token",
        "unauthenticated",
        "401 unauthorized",
        "http 401",
        "invalid authentication credentials",
        "invalid_token",
        "revoked",
        "bad credentials",
        "authentication failed",
        "auth failed",
        "login required",
        "rclone config reconnect",
        "re-authenticate",
        "reauthenticate",
    )

    private val permissionMarkers = listOf(
        "access_denied",
        "insufficientpermissions",
        "insufficient permissions",
        "insufficient authentication scopes",
        "permission denied",
        "403 forbidden",
        "http 403",
        "forbidden",
        "unauthorized_client",
        "does not have permission",
        "not authorized",
        "access denied",
        "operation not permitted",
    )

    private val configMarkers = listOf(
        "couldn't find section",
        "didn't find section",
        "failed to create file system",
        "config not found",
        "unknown backend",
        "no such backend",
        "couldn't find type of fs",
        "invalid configuration",
        "invalid_client",
        "invalid client_id",
        "invalid client_secret",
        "missing required",
        "bad syntax",
        "unknown flag",
        "invalid parameter",
    )

    private val networkMarkers = listOf(
        "no such host",
        "connection refused",
        "connection reset",
        "network is unreachable",
        "i/o timeout",
        "context deadline exceeded",
        "tls handshake timeout",
        "unexpected eof",
        "broken pipe",
        "dial tcp",
        "temporary failure in name resolution",
        "timeout",
        "timed out",
        "offline",
        "unreachable",
        "no route to host",
    )

    private val unavailableMarkers = listOf(
        "service unavailable",
        "temporarily unavailable",
        "internal server error",
        "bad gateway",
        "gateway timeout",
        "rate limit",
        "quota exceeded",
        "too many requests",
        "429 ",
        "502 ",
        "503 ",
        "504 ",
        "404 ",
        "directory not found",
        "object not found",
        "not found",
        "librclone.aar",
        "motor rclone no listo",
    )

    fun classify(
        error: Throwable? = null,
        message: String = error?.message.orEmpty(),
        httpStatus: Int? = null,
    ): RemoteHealthStatus {
        val combined = buildString {
            if (message.isNotBlank()) append(message)
            val errMsg = error?.message.orEmpty()
            if (errMsg.isNotBlank() && errMsg != message) {
                if (isNotEmpty()) append(' ')
                append(errMsg)
            }
        }.lowercase()

        val effectiveHttp = httpStatus ?: (error as? RcloneRpcException)?.statusCode

        // Explicit backend/HTTP auth errors take precedence over generic 500 RC wrapper status.
        if (effectiveHttp == 401 || authExpiredMarkers.any { combined.contains(it) }) {
            return RemoteHealthStatus.AUTH_EXPIRED
        }
        if (effectiveHttp == 403 || permissionMarkers.any { combined.contains(it) }) {
            return RemoteHealthStatus.PERMISSION_DENIED
        }
        if (configMarkers.any { combined.contains(it) }) {
            return RemoteHealthStatus.CONFIG_ERROR
        }
        if (networkMarkers.any { combined.contains(it) }) {
            return RemoteHealthStatus.NETWORK_ERROR
        }
        if (effectiveHttp == 404 || effectiveHttp == 429 || effectiveHttp == 502 || effectiveHttp == 503 || effectiveHttp == 504 ||
            unavailableMarkers.any { combined.contains(it) }
        ) {
            return RemoteHealthStatus.UNAVAILABLE
        }
        // Fallback only when a bare "unauthorized" word appears without 403 context.
        if (combined.contains("unauthorized")) {
            return RemoteHealthStatus.AUTH_EXPIRED
        }
        return RemoteHealthStatus.UNAVAILABLE
    }
}

enum class ReconnectPhase(val label: String) {
    IDLE("Inactivo"),
    STARTING("Iniciando"),
    AWAITING_ANSWER("Esperando respuesta"),
    WAITING_OAUTH_BROWSER("Esperando autenticación"),
    AUTHENTICATING("Autenticando"),
    VERIFYING("Verificando"),
    COMPLETED("Completado"),
    ERROR("Error"),
    CANCELLED("Cancelado"),
    NOT_APPLICABLE("No aplicable"),
}

@Immutable
data class ReconnectUiState(
    val remoteName: String = "",
    val remoteType: String = "",
    val phase: ReconnectPhase = ReconnectPhase.IDLE,
    val statusMessage: String = "",
    val pendingStateToken: String = "",
    val pendingOption: RcloneProviderOption? = null,
    val pendingAnswer: String = "",
    val oauthUrl: String? = null,
    val oauthAutoOpened: Boolean = false,
    val supportsOAuth: Boolean = false,
    val nonOAuthHint: String? = null,
    val error: String? = null,
    val configPreserved: Boolean = true,
    val verificationSummary: String? = null,
    val healthStatus: RemoteHealthStatus = RemoteHealthStatus.UNKNOWN,
    val oauthPollAttempts: Int = 0,
    val oauthServerStatus: String? = null,
) {
    val isActive: Boolean
        get() = phase == ReconnectPhase.STARTING ||
            phase == ReconnectPhase.AWAITING_ANSWER ||
            phase == ReconnectPhase.WAITING_OAUTH_BROWSER ||
            phase == ReconnectPhase.AUTHENTICATING ||
            phase == ReconnectPhase.VERIFYING

    val isCancellable: Boolean
        get() = isActive
}

@Immutable
data class RemoteConnectionCheck(
    val healthStatus: RemoteHealthStatus,
    val statusMessage: String,
    val fsInfo: com.example.engine.FsInfo? = null,
    val quota: com.example.engine.RemoteQuota? = null,
)

/**
 * Backend-agnostic helpers for detecting and handling rclone OAuth post-config flows.
 */
object OAuthFlowHelper {

    private val urlRegex = Regex("""https?://[^\s"'<>]+""")
    private val trailingPunctuation = charArrayOf('.', ',', ';', ')', ']', '>', '\'', '"')

    fun extractHttpUrl(text: String): String? {
        val raw = urlRegex.find(text)?.value ?: return null
        val cleaned = raw.trimEnd(*trailingPunctuation)
        return cleaned.takeIf(::isSafeBrowserUrl)
    }

    fun isSafeBrowserUrl(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase() ?: return false
        return (scheme == "http" || scheme == "https") && !parsed.host.isNullOrBlank()
    }

    /**
     * Never display OAuth query strings (state, code, scope tokens) in UI text or logs.
     */
    fun sanitizeOAuthDisplayUrl(url: String): String {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return "[URL OAuth]"
        val portPart = if (parsed.port > 0) ":${parsed.port}" else ""
        val pathPart = parsed.path.orEmpty()
        return "${parsed.scheme}://${parsed.host}$portPart$pathPart"
    }

    /**
     * Detects dynamically whether an rclone backend supports OAuth based on its option metadata
     * or existing config keys, without hardcoding specific provider names.
     */
    fun supportsOAuth(provider: RcloneProvider?, existingConfigKeys: Set<String>): Boolean {
        if (existingConfigKeys.any { it.equals("token", ignoreCase = true) }) {
            return true
        }
        val opts = provider?.options.orEmpty()
        if (opts.any { it.name.equals("token", ignoreCase = true) }) {
            return true
        }
        return opts.any { opt ->
            opt.help.contains("oauth", ignoreCase = true) ||
                opt.groups.contains("oauth", ignoreCase = true)
        }
    }

    fun isOAuthRefreshConfirm(option: RcloneProviderOption?): Boolean =
        option?.name.equals("config_refresh_token", ignoreCase = true)

    fun isLocalOAuthConfirmation(option: RcloneProviderOption?): Boolean =
        option?.name.equals("config_is_local", ignoreCase = true)

    fun isManualAuthCodeOption(option: RcloneProviderOption?): Boolean {
        val name = option?.name.orEmpty().lowercase()
        return name == "config_verification_code" || name == "config_token"
    }

    fun defaultAnswerFor(option: RcloneProviderOption): String = when {
        isOAuthRefreshConfirm(option) -> "true"
        isLocalOAuthConfirmation(option) -> "true"
        option.valueStr.isNotEmpty() -> option.valueStr
        !option.defaultJson.isNullOrBlank() && option.defaultJson != "null" -> option.defaultJson
        else -> ""
    }
}
