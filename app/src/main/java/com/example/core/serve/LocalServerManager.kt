package com.example.core.serve

import com.example.core.security.LogSanitizer
import com.example.engine.EngineStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coordinates lifecycle of multiple independent `rclone serve` instances:
 * - Prevents duplicate starts with a mutex.
 * - Validates ports (configured conflicts + live socket bind check) before invoking `serve/start`.
 * - Zeroes unsealed passwords in `finally`.
 * - Never logs passwords or sensitive query/header values.
 * - Drives [onActiveServersChanged] so [com.example.service.LocalServerService] stays in sync.
 */
class LocalServerManager(
    private val repository: LocalServerRepository,
    private val serveEngine: RcloneServeEngine,
    private val ensureEngineReady: suspend () -> EngineStatus,
    private val listConfiguredRemotes: suspend () -> Result<Set<String>>,
    private val lanAddressesProvider: () -> List<String> = NetworkAddressProvider::getLocalIpv4Addresses,
    private val socketBindableCheck: (String, Int) -> Boolean = ServerValidator::isSocketBindable,
    private val logger: (level: String, message: String) -> Unit = { _, _ -> },
    private val onActiveServersChanged: (List<ActiveServerNotificationSummary>) -> Unit = {},
    private val activeWifiInterfaceProvider: () -> NetworkInterfaceInfo? = { null },
) {
    private val mutex = Mutex()

    private val _runtimeStates = MutableStateFlow<Map<Long, LocalServerRuntimeInfo>>(emptyMap())
    val runtimeStates: StateFlow<Map<Long, LocalServerRuntimeInfo>> = _runtimeStates.asStateFlow()

    private val _supportedProtocols = MutableStateFlow<Set<String>>(emptySet())
    val supportedProtocols: StateFlow<Set<String>> = _supportedProtocols.asStateFlow()

    private val _serveCapabilityError = MutableStateFlow<String?>(null)
    val serveCapabilityError: StateFlow<String?> = _serveCapabilityError.asStateFlow()

    suspend fun refreshCapabilities(): Result<Set<String>> = mutex.withLock {
        val eng = ensureEngineReady()
        if (eng !is EngineStatus.Ready) {
            _supportedProtocols.value = emptySet()
            val reason = when (eng) {
                is EngineStatus.NotBundled -> "Motor librclone.aar no está incluido en esta compilación."
                is EngineStatus.Error -> LogSanitizer.sanitize(eng.message)
                else -> "Motor rclone no está inicializado."
            }
            _serveCapabilityError.value = reason
            return@withLock Result.failure(IllegalStateException(reason))
        }

        val res = serveEngine.listSupportedTypes()
        res.fold(
            onSuccess = { types ->
                _supportedProtocols.value = types
                _serveCapabilityError.value = if (types.isEmpty()) {
                    "El motor librclone.aar no registró protocolos de servidor."
                } else {
                    null
                }
            },
            onFailure = { err ->
                _supportedProtocols.value = emptySet()
                _serveCapabilityError.value = LogSanitizer.sanitize(
                    err.message ?: "El motor librclone.aar no expone endpoints serve/*.",
                )
            },
        )
        res
    }

    suspend fun startServer(serverId: Long): Result<LocalServerRuntimeInfo> = mutex.withLock {
        startServerLocked(serverId)
    }

    suspend fun stopServer(serverId: Long): Result<Unit> = mutex.withLock {
        stopServerLocked(serverId)
    }

    suspend fun restartIfRunning(serverId: Long): Result<Unit> = mutex.withLock {
        val current = _runtimeStates.value[serverId]
        if (current?.state == LocalServerState.RUNNING || current?.state == LocalServerState.STARTING) {
            stopServerLocked(serverId).onFailure { return@withLock Result.failure(it) }
            startServerLocked(serverId).map { }
        } else {
            Result.success(Unit)
        }
    }

    suspend fun deleteServer(serverId: Long): Result<Unit> = mutex.withLock {
        val current = _runtimeStates.value[serverId]
        if (current?.state == LocalServerState.RUNNING || current?.state == LocalServerState.STARTING) {
            stopServerLocked(serverId)
        }
        repository.deleteServer(serverId)
        _runtimeStates.update { it - serverId }
        notifyServiceLocked()
        Result.success(Unit)
    }

    suspend fun stopAllServers(): Result<Unit> = mutex.withLock {
        val activeIds = _runtimeStates.value.values
            .filter { it.state == LocalServerState.RUNNING || it.state == LocalServerState.STARTING }
            .map { it.serverId }
        val res = if (activeIds.isNotEmpty()) {
            serveEngine.stopAllServers()
        } else {
            Result.success(Unit)
        }
        _runtimeStates.update { map ->
            map.mapValues { (id, info) ->
                if (info.state == LocalServerState.RUNNING || info.state == LocalServerState.STARTING) {
                    LocalServerRuntimeInfo(serverId = id, state = LocalServerState.STOPPED)
                } else {
                    info
                }
            }
        }
        notifyServiceLocked()
        logger("INFO", "Todos los servidores locales detenidos (${activeIds.size}).")
        res
    }

    /**
     * Reconciles active servers after an `rclone.conf` import/restore/change.
     * Stops any active server whose referenced remote no longer exists in the updated config.
     */
    suspend fun reconcileAfterConfigChange() = mutex.withLock {
        val activeEntries = _runtimeStates.value.values
            .filter { it.state == LocalServerState.RUNNING }
        if (activeEntries.isEmpty()) return@withLock

        val remotesSet = listConfiguredRemotes().getOrNull() ?: return@withLock
        val serversById = repository.getAllServers().associateBy { it.id }

        for (entry in activeEntries) {
            val cfg = serversById[entry.serverId]
            if (cfg == null) {
                stopServerLocked(entry.serverId)
                continue
            }
            val missingRemote = when (cfg.targetMode) {
                ServeTargetMode.SINGLE_REMOTE -> cfg.remoteName.takeIf { it.isNotBlank() && it !in remotesSet }
                ServeTargetMode.GROUPING_COMBINE, ServeTargetMode.GROUPING_UNION ->
                    cfg.sources.map { it.remoteName }.firstOrNull { it !in remotesSet }
            }
            if (missingRemote != null) {
                stopServerLocked(entry.serverId)
                setRuntimeState(
                    LocalServerRuntimeInfo(
                        serverId = entry.serverId,
                        state = LocalServerState.ERROR,
                        errorMessage = "Detenido: el remoto '$missingRemote' ya no existe en la configuración activa.",
                    ),
                )
                logger("WARN", "Servidor '${cfg.name}' detenido porque falta el remoto '$missingRemote'.")
            }
        }
        notifyServiceLocked()
    }

    /**
     * Synchronizes local state map with `serve/list` (e.g., if a server stopped externally).
     */
    suspend fun reconcileWithEngine() = mutex.withLock {
        val activeRes = serveEngine.listActiveServers()
        val activeById = activeRes.getOrNull()?.associateBy { it.id } ?: return@withLock
        var changed = false
        _runtimeStates.update { current ->
            current.mapValues { (serverId, info) ->
                val serveId = info.rcloneServeId
                if (info.state == LocalServerState.RUNNING && serveId != null && serveId !in activeById) {
                    changed = true
                    LocalServerRuntimeInfo(
                        serverId = serverId,
                        state = LocalServerState.ERROR,
                        errorMessage = "El servidor se detuvo inesperadamente en rclone.",
                    )
                } else {
                    info
                }
            }
        }
        if (changed) notifyServiceLocked()
    }

    private suspend fun startServerLocked(serverId: Long): Result<LocalServerRuntimeInfo> {
        val existingRuntime = _runtimeStates.value[serverId]
        if (existingRuntime?.state == LocalServerState.RUNNING) {
            return Result.success(existingRuntime)
        }
        if (existingRuntime?.state == LocalServerState.STARTING) {
            return Result.failure(IllegalStateException("El servidor ya está iniciándose."))
        }

        var config = repository.findServer(serverId)
            ?: return Result.failure(IllegalStateException("No se encontró la configuración del servidor."))

        // rclone starts SSDP on every eligible interface if "interface" is empty.
        // Pin SSDP and HTTP to the current Wi-Fi IPv4; do not persist this snapshot.
        if (config.protocol == ServerProtocol.DLNA) {
            val wifi = activeWifiInterfaceProvider()
                ?: return failStart(
                    serverId,
                    config.name,
                    "DLNA requiere Wi-Fi activa con IPv4 privada y multicast. KiwaSync no modifica el estado del Wi-Fi.",
                )
            config = config.copy(
                listenAddress = wifi.ipv4Address,
                dlnaInterfaceName = wifi.name,
                dlnaInterfaceIndex = wifi.interfaceIndex,
                dlnaInterfaceMtu = wifi.interfaceMtu,
                dlnaInterfaceIpv4PrefixLength = wifi.ipv4PrefixLength,
            )
            logger("INFO", "DLNA fijado a Wi-Fi ${wifi.name} (${wifi.ipv4Address}); SSDP no usará otras interfaces.")
        }

        setRuntimeState(
            LocalServerRuntimeInfo(serverId = serverId, state = LocalServerState.STARTING),
        )

        val eng = ensureEngineReady()
        if (eng !is EngineStatus.Ready) {
            val msg = when (eng) {
                is EngineStatus.NotBundled -> "Motor librclone.aar no está incluido en esta compilación."
                is EngineStatus.Error -> LogSanitizer.sanitize(eng.message)
                else -> "Motor rclone no inicializado."
            }
            return failStart(serverId, config.name, msg)
        }

        // Check protocol support dynamically against the real bundled engine
        val typesRes = serveEngine.listSupportedTypes()
        val supported = typesRes.getOrElse { err ->
            val msg = LogSanitizer.sanitize(err.message ?: "serve/types no disponible en librclone.aar.")
            _serveCapabilityError.value = msg
            return failStart(serverId, config.name, msg)
        }
        _supportedProtocols.value = supported
        _serveCapabilityError.value = null
        if (config.protocol.rcloneType !in supported) {
            return failStart(
                serverId,
                config.name,
                "El protocolo '${config.protocol.rcloneType}' no está registrado en este librclone.aar.",
            )
        }

        val allConfigs = repository.getAllServers()
        val activeConfigs = allConfigs.filter { other ->
            other.id != serverId &&
                _runtimeStates.value[other.id]?.state in setOf(LocalServerState.RUNNING, LocalServerState.STARTING)
        }
        val activePortConflict = activeConfigs.firstOrNull { other ->
            ServerValidator.addressesConflict(other.listenAddress, other.port, config.listenAddress, config.port)
        }
        if (activePortConflict != null) {
            return failStart(
                serverId,
                config.name,
                "El puerto ${config.port} ya está en uso por '${activePortConflict.name}' (${activePortConflict.listenAddress}).",
            )
        }

        val remotesSet = listConfiguredRemotes().getOrNull()
        val passwordChars = if (config.authEnabled) {
            repository.unsealPassword(serverId).getOrElse { err ->
                return failStart(
                    serverId,
                    config.name,
                    "No se pudo descifrar la contraseña del servidor: ${LogSanitizer.sanitize(err.message ?: "error Keystore")}",
                )
            }
        } else {
            null
        }

        return try {
            val validation = ServerValidator.validate(
                candidate = config,
                existingServers = activeConfigs,
                pendingPassword = passwordChars,
                availableRemotes = remotesSet,
            )
            if (!validation.isValid) {
                return failStart(serverId, config.name, validation.errors.first())
            }

            if (!socketBindableCheck(config.listenAddress, config.port)) {
                return failStart(
                    serverId,
                    config.name,
                    "No se puede enlazar ${config.listenAddress}:${config.port}. Es posible que otra aplicación o proceso esté usando ese puerto.",
                )
            }

            val startRes = serveEngine.startServer(config, passwordChars?.copyOf())
            startRes.fold(
                onSuccess = { handle ->
                    val lanIps = lanAddressesProvider()
                    val urls = ServeTargetBuilder.buildAccessUrls(config, lanIps)
                    val runningInfo = LocalServerRuntimeInfo(
                        serverId = serverId,
                        state = LocalServerState.RUNNING,
                        rcloneServeId = handle.id,
                        boundAddress = handle.addr.ifBlank { ServeTargetBuilder.formatListenAddr(config.listenAddress, config.port) },
                        accessUrls = urls,
                        errorMessage = null,
                        startedAtMs = System.currentTimeMillis(),
                    )
                    setRuntimeState(runningInfo)
                    notifyServiceLocked()
                    val modeText = if (config.effectiveReadOnly) "solo lectura" else "lectura/escritura"
                    logger("INFO", "Servidor '${config.name}' (${config.protocol.displayName}) activo en ${runningInfo.boundAddress} [$modeText].")
                    Result.success(runningInfo)
                },
                onFailure = { err ->
                    failStart(
                        serverId,
                        config.name,
                        LogSanitizer.sanitize(err.message ?: "No se pudo iniciar rclone serve."),
                    )
                },
            )
        } finally {
            passwordChars?.fill('\u0000')
        }
    }

    private suspend fun stopServerLocked(serverId: Long): Result<Unit> {
        val current = _runtimeStates.value[serverId]
        val serveId = current?.rcloneServeId
        val result = if (serveId != null) {
            serveEngine.stopServer(serveId)
        } else {
            Result.success(Unit)
        }
        setRuntimeState(LocalServerRuntimeInfo(serverId = serverId, state = LocalServerState.STOPPED))
        notifyServiceLocked()
        val name = repository.findServer(serverId)?.name ?: "#$serverId"
        if (result.isSuccess) {
            logger("INFO", "Servidor '$name' detenido correctamente.")
        } else {
            logger("WARN", "Aviso al detener '$name': ${LogSanitizer.sanitize(result.exceptionOrNull()?.message.orEmpty())}")
        }
        return result
    }

    private suspend fun failStart(serverId: Long, name: String, message: String): Result<LocalServerRuntimeInfo> {
        val clean = LogSanitizer.sanitize(message)
        setRuntimeState(
            LocalServerRuntimeInfo(
                serverId = serverId,
                state = LocalServerState.ERROR,
                errorMessage = clean,
            ),
        )
        notifyServiceLocked()
        logger("ERROR", "No se pudo iniciar '$name': $clean")
        return Result.failure(IllegalStateException(clean))
    }

    private fun setRuntimeState(info: LocalServerRuntimeInfo) {
        _runtimeStates.update { it + (info.serverId to info) }
    }

    private suspend fun notifyServiceLocked() {
        val allById = repository.getAllServers().associateBy { it.id }
        val active = _runtimeStates.value.values
            .filter { it.state == LocalServerState.RUNNING }
            .map {
                ActiveServerNotificationSummary(
                    serverId = it.serverId,
                    boundAddress = it.boundAddress.orEmpty(),
                    protocol = allById[it.serverId]?.protocol ?: ServerProtocol.WEBDAV,
                )
            }
        onActiveServersChanged(active)
    }
}

data class ActiveServerNotificationSummary(
    val serverId: Long,
    val boundAddress: String,
    val protocol: ServerProtocol = ServerProtocol.WEBDAV,
)
