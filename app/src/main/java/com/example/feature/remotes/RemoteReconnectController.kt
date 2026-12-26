package com.example.feature.remotes

import com.example.core.security.LogSanitizer
import com.example.engine.ConfigWizardResponse
import com.example.engine.EngineStatus
import com.example.engine.RcloneProvider
import com.example.engine.RcloneRcClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates the official rclone v1.76.1 reconnect flow:
 * - Calls `config/update` with empty parameters, `nonInteractive = true`, `all = false`
 *   so rclone executes `PostConfig` without deleting/recreating the remote or modifying
 *   unrelated parameters.
 * - Handles interactive prompts (`config_refresh_token`, `config_is_local`,
 *   `config_verification_code`, `config_token`, and backend post-config steps).
 * - Polls `config/oauthstatus` while `*oauth-do` runs so Custom Tabs can open the real
 *   OAuth authorization URL.
 * - Calls `config/oauthstop` on cancellation or timeout.
 * - Verifies connectivity via real rclone RC checks upon completion.
 */
class RemoteReconnectController(
    private val scope: CoroutineScope,
    private val rcClient: RcloneRcClient,
    private val ensureEngineReady: suspend () -> EngineStatus,
    private val verifyRemote: suspend (String) -> RemoteConnectionCheck,
    private val log: suspend (level: String, message: String) -> Unit,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val oauthPollTimeoutMs: Long = DEFAULT_OAUTH_TIMEOUT_MS,
) {
    private val _state = MutableStateFlow(ReconnectUiState())
    val state: StateFlow<ReconnectUiState> = _state.asStateFlow()

    private val lock = Any()
    private var activeJob: Job? = null
    private var oauthPollJob: Job? = null
    private var activeRemoteName: String? = null
    private var oauthServerPossiblyRunning: Boolean = false
    private var cancelRequested: Boolean = false
    private var declinedTokenReplace: Boolean = false

    fun start(
        summary: RemoteSummary,
        provider: RcloneProvider?,
    ): Boolean {
        synchronized(lock) {
            if (activeRemoteName != null && _state.value.isActive) {
                return false
            }
            activeRemoteName = summary.name
            cancelRequested = false
            declinedTokenReplace = false
            oauthServerPossiblyRunning = false
        }

        _state.value = ReconnectUiState(
            remoteName = summary.name,
            remoteType = summary.type,
            phase = ReconnectPhase.STARTING,
            statusMessage = "Comprobando motor rclone y opciones de '${summary.name}'...",
            configPreserved = true,
        )

        activeJob = scope.launch {
            runCatching {
                val eng = ensureEngineReady()
                if (eng !is EngineStatus.Ready) {
                    val msg = when (eng) {
                        is EngineStatus.NotBundled -> "librclone.aar no está incluido en esta compilación."
                        is EngineStatus.Error -> LogSanitizer.sanitize(eng.message)
                        else -> "El motor rclone no está listo."
                    }
                    finishError(
                        message = msg,
                        health = RemoteHealthStatus.UNAVAILABLE,
                    )
                    return@launch
                }

                // Read existing config keys in memory only (never log values) to detect OAuth support.
                val cfgKeys = rcClient.getRemoteConfig(summary.name)
                    .getOrDefault(emptyMap())
                    .keys
                val supportsOAuth = OAuthFlowHelper.supportsOAuth(provider, cfgKeys)

                _state.update {
                    it.copy(
                        supportsOAuth = supportsOAuth,
                        statusMessage = "Iniciando reconexión oficial de rclone para '${summary.name}'...",
                    )
                }
                log("INFO", "Inicio de reconexión para '${summary.name}' (backend=${summary.type}, oauth=$supportsOAuth)")

                // Official rclone v1.76.1 `config reconnect` invokes PostConfig with existing config intact.
                val res = rcClient.updateRemote(
                    name = summary.name,
                    parameters = emptyMap(),
                    nonInteractive = true,
                    all = false,
                )
                handleUpdateResponse(
                    remoteName = summary.name,
                    supportsOAuth = supportsOAuth,
                    result = res,
                    isInitialStep = true,
                )
            }.onFailure { throwable ->
                if (throwable is CancellationException) {
                    return@launch
                }
                val safe = LogSanitizer.sanitize(throwable.message ?: "Error al iniciar la reconexión")
                finishError(
                    message = safe,
                    health = RemoteErrorClassifier.classify(throwable, safe),
                )
            }
        }
        return true
    }

    fun updatePendingAnswer(value: String) {
        _state.update { current ->
            if (!current.isActive) current else current.copy(pendingAnswer = value, error = null)
        }
    }

    fun markOAuthUrlOpened() {
        _state.update { it.copy(oauthAutoOpened = true) }
    }

    fun submitAnswer() {
        val current = _state.value
        if (!current.isActive || current.pendingStateToken.isBlank()) return

        val option = current.pendingOption
        val answer = current.pendingAnswer
        if (option?.required == true &&
            option.defaultJson.isNullOrBlank() &&
            answer.isBlank()
        ) {
            _state.update { it.copy(error = "Debes responder: ${option.name}") }
            return
        }

        val isDecliningRefresh = OAuthFlowHelper.isOAuthRefreshConfirm(option) &&
            answer.equals("false", ignoreCase = true)
        val isStartingLocalOAuth = OAuthFlowHelper.isLocalOAuthConfirmation(option) &&
            answer.equals("true", ignoreCase = true)

        synchronized(lock) {
            declinedTokenReplace = isDecliningRefresh
        }

        activeJob?.cancel()
        activeJob = scope.launch {
            runCatching {
                _state.update {
                    it.copy(
                        phase = if (isStartingLocalOAuth) ReconnectPhase.AUTHENTICATING else ReconnectPhase.STARTING,
                        statusMessage = if (isStartingLocalOAuth) {
                            "Iniciando servidor local de autenticación OAuth..."
                        } else {
                            "Enviando respuesta a rclone..."
                        },
                        oauthUrl = if (isStartingLocalOAuth) null else it.oauthUrl,
                        oauthAutoOpened = if (isStartingLocalOAuth) false else it.oauthAutoOpened,
                        oauthPollAttempts = if (isStartingLocalOAuth) 0 else it.oauthPollAttempts,
                        oauthServerStatus = if (isStartingLocalOAuth) "consultando" else it.oauthServerStatus,
                        error = null,
                    )
                }

                if (isStartingLocalOAuth) {
                    synchronized(lock) { oauthServerPossiblyRunning = true }
                    startOAuthStatusPolling()
                }

                val res = try {
                    rcClient.updateRemote(
                        name = current.remoteName,
                        parameters = emptyMap(),
                        nonInteractive = true,
                        all = false,
                        state = current.pendingStateToken,
                        result = answer,
                    )
                } finally {
                    if (isStartingLocalOAuth) {
                        stopOAuthStatusPolling()
                        synchronized(lock) { oauthServerPossiblyRunning = false }
                    }
                }

                handleUpdateResponse(
                    remoteName = current.remoteName,
                    supportsOAuth = current.supportsOAuth,
                    result = res,
                    isInitialStep = false,
                )
            }.onFailure { throwable ->
                if (throwable is CancellationException) {
                    return@launch
                }
                val safe = LogSanitizer.sanitize(throwable.message ?: "Error durante la reconexión")
                finishError(
                    message = safe,
                    health = RemoteErrorClassifier.classify(throwable, safe),
                )
            }
        }
    }

    fun cancel() {
        val remoteName: String
        val shouldStopOAuth: Boolean
        synchronized(lock) {
            if (cancelRequested && !_state.value.isActive) return
            cancelRequested = true
            remoteName = activeRemoteName ?: _state.value.remoteName
            shouldStopOAuth = oauthServerPossiblyRunning
            oauthServerPossiblyRunning = false
            activeRemoteName = null
        }

        val jobToCancel = activeJob
        activeJob = null
        stopOAuthStatusPolling()
        jobToCancel?.cancel()

        scope.launch {
            if (shouldStopOAuth) {
                rcClient.stopOAuth().onFailure { err ->
                    val safe = LogSanitizer.sanitize(err.message.orEmpty())
                    if (!safe.contains("no oauth authentication is in progress", ignoreCase = true)) {
                        log("WARN", "Aviso al detener OAuth para '$remoteName': $safe")
                    }
                }
            }
            if (remoteName.isNotBlank()) {
                log("INFO", "Reconexión cancelada para '$remoteName'. Configuración previa conservada.")
            }
        }

        _state.update {
            it.copy(
                phase = ReconnectPhase.CANCELLED,
                statusMessage = "Reconexión cancelada. La configuración previa de '$remoteName' se conserva intacta.",
                pendingStateToken = "",
                pendingOption = null,
                pendingAnswer = "",
                oauthUrl = null,
                error = null,
                configPreserved = true,
            )
        }
    }

    fun reset() {
        if (_state.value.isActive) {
            cancel()
        }
        synchronized(lock) {
            activeRemoteName = null
            cancelRequested = false
            declinedTokenReplace = false
        }
        _state.value = ReconnectUiState()
    }

    private fun startOAuthStatusPolling() {
        stopOAuthStatusPolling()
        oauthPollJob = scope.launch {
            val startedAt = System.currentTimeMillis()
            var urlCaptured = false
            while (isActive && !urlCaptured) {
                if (System.currentTimeMillis() - startedAt > oauthPollTimeoutMs) {
                    val remote = _state.value.remoteName
                    log("WARN", "Tiempo de espera OAuth agotado para '$remote'.")
                    rcClient.stopOAuth()
                    finishError(
                        message = "Tiempo de espera agotado al esperar la autenticación en el navegador.",
                        health = RemoteHealthStatus.UNAVAILABLE,
                    )
                    return@launch
                }

                val attempt = _state.value.oauthPollAttempts + 1
                _state.update { current ->
                    if (!current.isActive) current else current.copy(oauthPollAttempts = attempt)
                }
                val statusRes = rcClient.getOAuthStatus()
                statusRes.onSuccess { st ->
                    val url = st.authUrl
                    if (url.isNullOrBlank()) {
                        val detail = when (st.status.lowercase()) {
                            "stopped" -> "rclone informa que el servidor OAuth todavía no está iniciado."
                            "running" -> "rclone informa que el servidor está activo, pero todavía no entrega la URL."
                            else -> "rclone informa estado '${st.status}'."
                        }
                        _state.update { current ->
                            if (!current.isActive) current else current.copy(
                                oauthServerStatus = st.status,
                                statusMessage = "$detail Consulta RC #$attempt.",
                                error = null,
                            )
                        }
                        if (attempt == 1 || attempt % 5 == 0) {
                            log("INFO", "OAuth '${_state.value.remoteName}': config/oauthstatus #$attempt -> ${st.status}; URL aún no disponible.")
                        }
                    } else {
                        _state.update { current ->
                            if (!current.isActive) current else current.copy(oauthServerStatus = st.status)
                        }
                    }
                    // Some rclone builds briefly report a transitional status while the
                    // local callback server is already publishing its URL. The URL is the
                    // decisive signal; do not require status == "running" as well.
                    if (!url.isNullOrBlank() && OAuthFlowHelper.isSafeBrowserUrl(url)) {
                        urlCaptured = true
                        _state.update { current ->
                            if (!current.isActive) {
                                current
                            } else {
                                current.copy(
                                    phase = ReconnectPhase.WAITING_OAUTH_BROWSER,
                                    oauthUrl = url,
                                    statusMessage = "Completa la autenticación en el navegador. KiwaSync continuará automáticamente al volver.",
                                    error = null,
                                )
                            }
                        }
                        log(
                            "INFO",
                            "URL OAuth detectada para '${_state.value.remoteName}': ${OAuthFlowHelper.sanitizeOAuthDisplayUrl(url)}",
                        )
                    }
                }.onFailure { err ->
                    val safe = LogSanitizer.sanitize(err.message.orEmpty())
                    if (safe.contains("404") || safe.contains("unknown", ignoreCase = true) || safe.contains("not found", ignoreCase = true)) {
                        // A transient/missing status endpoint must not terminate this
                        // polling coroutine: doing so leaves the dialog stuck forever in
                        // AUTHENTICATING and prevents the timeout from ever being reached.
                        _state.update { current ->
                            if (!current.isActive) current else current.copy(
                                oauthServerStatus = "error",
                                statusMessage = "Falló config/oauthstatus en la consulta #$attempt. Reintentando…",
                                error = "No se pudo consultar config/oauthstatus: $safe",
                            )
                        }
                    } else {
                        _state.update { current ->
                            if (!current.isActive) current else current.copy(
                                oauthServerStatus = "error",
                                statusMessage = "Esperando la URL de autorización de rclone… Consulta RC #$attempt.",
                                error = safe.takeIf { it.isNotBlank() },
                            )
                        }
                    }
                }

                if (!urlCaptured) {
                    delay(pollIntervalMs)
                }
            }
        }
    }

    private fun stopOAuthStatusPolling() {
        oauthPollJob?.cancel()
        oauthPollJob = null
    }

    private suspend fun handleUpdateResponse(
        remoteName: String,
        supportsOAuth: Boolean,
        result: Result<ConfigWizardResponse>,
        isInitialStep: Boolean,
    ) {
        if (synchronized(lock) { cancelRequested }) return

        result.fold(
            onSuccess = { resp ->
                if (resp.error.isNotBlank()) {
                    val safeErr = LogSanitizer.sanitize(resp.error)
                    finishError(
                        message = safeErr,
                        health = RemoteErrorClassifier.classify(message = safeErr),
                    )
                    return@fold
                }

                if (resp.state.isNotBlank() && resp.option != null) {
                    val option = resp.option
                    val detectedUrl = OAuthFlowHelper.extractHttpUrl(option.help)
                    val promptMsg = when {
                        OAuthFlowHelper.isOAuthRefreshConfirm(option) ->
                            "rclone indica que ya existe un token. Confirma si deseas reemplazarlo para reconectar."
                        OAuthFlowHelper.isLocalOAuthConfirmation(option) ->
                            "Elige si deseas autenticar automáticamente en el navegador (Custom Tabs) o usar modo manual."
                        OAuthFlowHelper.isManualAuthCodeOption(option) ->
                            "Completa la autenticación externa y pega el código o token solicitado."
                        else -> "rclone requiere una respuesta adicional (${option.name})."
                    }
                    _state.update {
                        it.copy(
                            phase = ReconnectPhase.AWAITING_ANSWER,
                            statusMessage = promptMsg,
                            pendingStateToken = resp.state,
                            pendingOption = option,
                            pendingAnswer = OAuthFlowHelper.defaultAnswerFor(option),
                            oauthUrl = detectedUrl,
                            oauthAutoOpened = false,
                            error = null,
                        )
                    }
                    return@fold
                }

                // Empty state and empty error: check whether user declined refresh, backend is non-OAuth, or auth finished.
                if (synchronized(lock) { declinedTokenReplace }) {
                    synchronized(lock) { activeRemoteName = null }
                    _state.update {
                        it.copy(
                            phase = ReconnectPhase.CANCELLED,
                            statusMessage = "Se conservó el token actual sin cambios.",
                            pendingStateToken = "",
                            pendingOption = null,
                            pendingAnswer = "",
                            oauthUrl = null,
                            configPreserved = true,
                        )
                    }
                    log("INFO", "Reconexión omitida para '$remoteName': usuario conservó el token actual.")
                    return@fold
                }

                if (isInitialStep && !supportsOAuth) {
                    synchronized(lock) { activeRemoteName = null }
                    val hint = "El backend '${_state.value.remoteType}' no utiliza un flujo OAuth interactivo de reconexión. Si cambiaron la contraseña, clave API o endpoint, usa «Editar credenciales»."
                    _state.update {
                        it.copy(
                            phase = ReconnectPhase.NOT_APPLICABLE,
                            statusMessage = "Este remoto no requiere reconexión OAuth interactiva.",
                            nonOAuthHint = hint,
                            pendingStateToken = "",
                            pendingOption = null,
                            pendingAnswer = "",
                            oauthUrl = null,
                            configPreserved = true,
                        )
                    }
                    log("INFO", "Reconexión OAuth no aplicable para '$remoteName' (backend=${_state.value.remoteType}).")
                    return@fold
                }

                verifyAfterReconnect(remoteName)
            },
            onFailure = { error ->
                if (error is CancellationException) return@fold
                val safeErr = LogSanitizer.sanitize(error.message ?: "Error al ejecutar la reconexión en rclone")
                finishError(
                    message = safeErr,
                    health = RemoteErrorClassifier.classify(error, safeErr),
                )
            },
        )
    }

    private suspend fun verifyAfterReconnect(remoteName: String) {
        if (synchronized(lock) { cancelRequested }) return

        _state.update {
            it.copy(
                phase = ReconnectPhase.VERIFYING,
                statusMessage = "Verificando la conexión real de '$remoteName' con rclone...",
                pendingStateToken = "",
                pendingOption = null,
                pendingAnswer = "",
                oauthUrl = null,
                error = null,
            )
        }

        val check = verifyRemote(remoteName)
        if (synchronized(lock) { cancelRequested }) return

        synchronized(lock) { activeRemoteName = null }

        if (check.healthStatus == RemoteHealthStatus.CONNECTED) {
            _state.update {
                it.copy(
                    phase = ReconnectPhase.COMPLETED,
                    statusMessage = "Reconexión completada y verificada correctamente.",
                    verificationSummary = check.statusMessage,
                    healthStatus = RemoteHealthStatus.CONNECTED,
                    configPreserved = true,
                    error = null,
                )
            }
            log("INFO", "Reconexión verificada OK para '$remoteName'.")
        } else {
            _state.update {
                it.copy(
                    phase = ReconnectPhase.ERROR,
                    statusMessage = "El proceso terminó, pero la verificación detectó: ${check.healthStatus.label}.",
                    verificationSummary = check.statusMessage,
                    healthStatus = check.healthStatus,
                    error = LogSanitizer.sanitize(check.statusMessage),
                    configPreserved = true,
                )
            }
            log("WARN", "Reconexión de '$remoteName' no verificada (${check.healthStatus.name}): ${check.statusMessage}")
        }
    }

    private suspend fun finishError(message: String, health: RemoteHealthStatus) {
        val remoteName = synchronized(lock) {
            val name = activeRemoteName ?: _state.value.remoteName
            activeRemoteName = null
            oauthServerPossiblyRunning = false
            name
        }
        stopOAuthStatusPolling()
        val safe = LogSanitizer.sanitize(message)
        _state.update {
            it.copy(
                phase = ReconnectPhase.ERROR,
                statusMessage = "No se pudo completar la reconexión (${health.label}). La configuración previa se conserva.",
                error = safe,
                healthStatus = health,
                pendingStateToken = "",
                pendingOption = null,
                pendingAnswer = "",
                oauthUrl = null,
                configPreserved = true,
            )
        }
        if (remoteName.isNotBlank()) {
            log("WARN", "Error al reconectar '$remoteName' (${health.name}): $safe")
        }
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 400L
        const val DEFAULT_OAUTH_TIMEOUT_MS = 180_000L
    }
}
