package com.example.engine

import com.example.core.security.LogSanitizer
import java.lang.reflect.Method
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class EngineInitConfig(
    val configFilePath: String,
    val tempDirPath: String,
    val cacheDirPath: String,
    val configPassphrase: CharArray?,
    val goMemLimitMb: Int = 256,
) {
    fun clearPassphrase() {
        configPassphrase?.fill('\u0000')
    }
}

sealed interface EngineStatus {
    data class NotBundled(
        val expectedArtifact: String = "app/libs/librclone.aar",
        val expectedBridgeClass: String = GOMOBILE_CLASS_NAME,
    ) : EngineStatus

    data object Uninitialized : EngineStatus
    data object Initializing : EngineStatus
    data class Ready(
        val rcloneVersion: String,
        val hasEnvShim: Boolean,
        val configPath: String,
    ) : EngineStatus

    data class Error(val message: String) : EngineStatus

    companion object {
        const val GOMOBILE_CLASS_NAME = "org.rclone.gomobile.Gomobile"
    }
}

data class RcCallResult(
    val status: Int,
    val outputJson: String,
) {
    val isSuccess: Boolean get() = status in 200..299

    fun extractErrorMessage(): String {
        if (isSuccess) return ""
        return runCatching {
            val obj = JSONObject(outputJson)
            obj.optString("error").ifBlank { outputJson }
        }.getOrDefault(outputJson.ifBlank { "Error HTTP $status" })
            .let(LogSanitizer::sanitize)
    }
}

/**
 * Decoupled contract isolating KiwaSync from the underlying native rclone bridge.
 * Never simulates responses when `librclone.aar` is absent.
 */
interface RcloneEngine {
    val status: StateFlow<EngineStatus>
    suspend fun probeAvailability(): EngineStatus
    suspend fun initializeOnce(config: EngineInitConfig): EngineStatus
    suspend fun reloadConfig(config: EngineInitConfig): EngineStatus = initializeOnce(config)
    suspend fun callRpc(method: String, inputJson: String = "{}"): Result<RcCallResult>
    suspend fun shutdown()
}

class LibrcloneEngine(
    private val logCallback: ((level: String, message: String) -> Unit)? = null,
) : RcloneEngine {

    // Lifecycle operations take the write lock; independent RC calls take the read lock.
    // OAuth config/update waits for the browser callback while oauthstatus/oauthstop must run concurrently.
    private val lifecycleLock = ReentrantReadWriteLock()
    // Keep ordinary RC work serialized, but let OAuth status/cancellation bypass this gate.
    private val rpcMutex = Mutex()
    private val _status = MutableStateFlow<EngineStatus>(EngineStatus.Uninitialized)
    override val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private var initializedOnce = false
    private var bridgeClass: Class<*>? = null
    private var initMethod: Method? = null
    private var rpcMethod: Method? = null
    private var finalizeMethod: Method? = null

    // Minimal documented shim methods from native/rclone-android/patches/kiwasync_env.go
    private var setEnvMethod: Method? = null
    private var setConfigPathMethod: Method? = null
    private var setConfigPasswordMethod: Method? = null
    private var clearConfigPasswordMethod: Method? = null

    override suspend fun probeAvailability(): EngineStatus = withContext(Dispatchers.IO) {
        lifecycleLock.write {
            resolveBridgeLocked()
            _status.value
        }
    }

    override suspend fun initializeOnce(config: EngineInitConfig): EngineStatus =
        withContext(Dispatchers.IO) {
            lifecycleLock.write {
                if (initializedOnce && _status.value is EngineStatus.Ready) {
                    config.clearPassphrase()
                    return@withLock _status.value
                }
                if (!resolveBridgeLocked()) {
                    config.clearPassphrase()
                    return@withLock _status.value
                }

                _status.value = EngineStatus.Initializing
                val hasEnvShim = setConfigPathMethod != null && setEnvMethod != null

                try {
                    // 1. Configure Go process environment STRICTLY before rcloneInitialize()
                    if (hasEnvShim) {
                        val configDir = java.io.File(config.configFilePath).parentFile?.absolutePath ?: config.tempDirPath
                        setEnvMethod?.invoke(null, "TMPDIR", config.tempDirPath)
                        setEnvMethod?.invoke(null, "RCLONE_TEMP_DIR", config.tempDirPath)
                        setEnvMethod?.invoke(null, "RCLONE_CACHE_DIR", config.cacheDirPath)
                        setEnvMethod?.invoke(null, "HOME", configDir)
                        setEnvMethod?.invoke(null, "XDG_CONFIG_HOME", configDir)
                        setEnvMethod?.invoke(null, "XDG_CACHE_HOME", config.cacheDirPath)
                        setEnvMethod?.invoke(null, "RCLONE_ASK_PASSWORD", "false")
                        setEnvMethod?.invoke(null, "GOMEMLIMIT", "${config.goMemLimitMb.coerceAtLeast(128)}MiB")
                        setConfigPathMethod?.invoke(null, config.configFilePath)

                        val passChars = config.configPassphrase
                        if (passChars != null && passChars.isNotEmpty()) {
                            setConfigPasswordMethod?.invoke(null, String(passChars))
                        }
                    }

                    // 2. Initialize official rclone library
                    initMethod?.invoke(null)

                    // 3. Defense-in-depth: also assert config path & password via RC API
                    val setPathPayload = JSONObject().put("path", config.configFilePath).toString()
                    val setPathRes = invokeRpcLocked("config/setpath", setPathPayload)
                    if (!setPathRes.isSuccess) {
                        logSafe("WARN", "config/setpath respondió HTTP ${setPathRes.status}: ${setPathRes.extractErrorMessage()}")
                    }

                    val passChars = config.configPassphrase
                    if (passChars != null && passChars.isNotEmpty() && !hasEnvShim) {
                        // Fallback if an upstream AAR without kiwasync_env.go is used
                        val unlockPayload = JSONObject()
                            .put("configPassword", String(passChars))
                            .toString()
                        val unlockRes = invokeRpcLocked("config/unlock", unlockPayload)
                        if (!unlockRes.isSuccess) {
                            logSafe("WARN", "config/unlock respondió HTTP ${unlockRes.status}")
                        }
                    }

                    // 4. Query real version via core/version
                    val versionRes = invokeRpcLocked("core/version", "{}")
                    if (!versionRes.isSuccess) {
                        val errMsg = "core/version respondió HTTP ${versionRes.status}: ${versionRes.extractErrorMessage()}"
                        logSafe("ERROR", errMsg)
                        _status.value = EngineStatus.Error(errMsg)
                        return@withLock _status.value
                    }

                    val versionStr = runCatching {
                        JSONObject(versionRes.outputJson).optString("version", versionRes.outputJson)
                    }.getOrDefault(versionRes.outputJson)

                    initializedOnce = true
                    _status.value = EngineStatus.Ready(
                        rcloneVersion = versionStr,
                        hasEnvShim = hasEnvShim,
                        configPath = config.configFilePath,
                    )
                    logSafe("INFO", "Motor rclone inicializado: $versionStr (envShim=$hasEnvShim)")
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    val msg = LogSanitizer.sanitize(cause.message ?: "Fallo al inicializar librclone")
                    logSafe("ERROR", "Error al inicializar motor: $msg")
                    _status.value = EngineStatus.Error(msg)
                } finally {
                    config.clearPassphrase()
                }
                _status.value
            }
        }

    override suspend fun reloadConfig(config: EngineInitConfig): EngineStatus =
        withContext(Dispatchers.IO) {
            lifecycleLock.write {
                if (!resolveBridgeLocked()) {
                    config.clearPassphrase()
                    return@withLock _status.value
                }
                val hasEnvShim = setConfigPathMethod != null && setEnvMethod != null
                try {
                    if (hasEnvShim) {
                        setConfigPathMethod?.invoke(null, config.configFilePath)
                        val passChars = config.configPassphrase
                        if (passChars != null && passChars.isNotEmpty()) {
                            setConfigPasswordMethod?.invoke(null, String(passChars))
                        } else {
                            clearConfigPasswordMethod?.invoke(null)
                        }
                    }

                    if (!initializedOnce) {
                        if (hasEnvShim) {
                            val configDir = java.io.File(config.configFilePath).parentFile?.absolutePath ?: config.tempDirPath
                            setEnvMethod?.invoke(null, "TMPDIR", config.tempDirPath)
                            setEnvMethod?.invoke(null, "RCLONE_TEMP_DIR", config.tempDirPath)
                            setEnvMethod?.invoke(null, "RCLONE_CACHE_DIR", config.cacheDirPath)
                            setEnvMethod?.invoke(null, "HOME", configDir)
                            setEnvMethod?.invoke(null, "XDG_CONFIG_HOME", configDir)
                            setEnvMethod?.invoke(null, "XDG_CACHE_HOME", config.cacheDirPath)
                            setEnvMethod?.invoke(null, "RCLONE_ASK_PASSWORD", "false")
                            setEnvMethod?.invoke(null, "GOMEMLIMIT", "${config.goMemLimitMb.coerceAtLeast(128)}MiB")
                        }
                        initMethod?.invoke(null)
                    }

                    val setPathPayload = JSONObject().put("path", config.configFilePath).toString()
                    val setPathRes = invokeRpcLocked("config/setpath", setPathPayload)
                    if (!setPathRes.isSuccess) {
                        logSafe("WARN", "config/setpath respondió HTTP ${setPathRes.status}: ${setPathRes.extractErrorMessage()}")
                    }

                    val passChars = config.configPassphrase
                    if (passChars != null && passChars.isNotEmpty()) {
                        val unlockPayload = JSONObject()
                            .put("configPassword", String(passChars))
                            .toString()
                        val unlockRes = invokeRpcLocked("config/unlock", unlockPayload)
                        if (!unlockRes.isSuccess) {
                            logSafe("WARN", "config/unlock respondió HTTP ${unlockRes.status}: ${unlockRes.extractErrorMessage()}")
                        }
                    }

                    val versionRes = invokeRpcLocked("core/version", "{}")
                    if (!versionRes.isSuccess) {
                        val errMsg = "core/version respondió HTTP ${versionRes.status}: ${versionRes.extractErrorMessage()}"
                        logSafe("ERROR", errMsg)
                        _status.value = EngineStatus.Error(errMsg)
                        return@withLock _status.value
                    }
                    val versionStr = runCatching {
                        JSONObject(versionRes.outputJson).optString("version", versionRes.outputJson)
                    }.getOrDefault(versionRes.outputJson)

                    initializedOnce = true
                    _status.value = EngineStatus.Ready(
                        rcloneVersion = versionStr,
                        hasEnvShim = hasEnvShim,
                        configPath = config.configFilePath,
                    )
                    logSafe("INFO", "Configuración de rclone recargada: $versionStr")
                } catch (e: Throwable) {
                    val cause = e.cause ?: e
                    val msg = LogSanitizer.sanitize(cause.message ?: "Fallo al recargar configuración en librclone")
                    logSafe("ERROR", "Error al recargar motor: $msg")
                    _status.value = EngineStatus.Error(msg)
                } finally {
                    config.clearPassphrase()
                }
                _status.value
            }
        }

    override suspend fun callRpc(method: String, inputJson: String): Result<RcCallResult> =
        withContext(Dispatchers.IO) {
            // rclone config/update blocks until the OAuth browser callback arrives.
            // These two RC methods must bypass rpcMutex or the OAuth flow deadlocks:
            // config/oauthstatus cannot reveal the URL and config/oauthstop cannot cancel it.
            val invoke = {
                lifecycleLock.read {
                    if (_status.value !is EngineStatus.Ready) {
                        Result.failure(
                            IllegalStateException("Motor rclone no inicializado (${_status.value})"),
                        )
                    } else {
                        runCatching {
                            invokeRpcLocked(method, inputJson)
                        }.onFailure { error ->
                            val cause = error.cause ?: error
                            logSafe("ERROR", "RPC $method falló: ${LogSanitizer.sanitize(cause.message ?: "error")}")
                        }
                    }
                }
            }
            if (method == "config/oauthstatus" || method == "config/oauthstop") {
                invoke()
            } else {
                rpcMutex.withLock { invoke() }
            }
        }

    override suspend fun shutdown() {
        withContext(Dispatchers.IO) {
            lifecycleLock.write {
                runCatching { clearConfigPasswordMethod?.invoke(null) }
                runCatching { finalizeMethod?.invoke(null) }
                initializedOnce = false
                if (bridgeClass != null) {
                    _status.value = EngineStatus.Uninitialized
                }
                logSafe("INFO", "Motor rclone finalizado.")
            }
        }
    }

    private fun resolveBridgeLocked(): Boolean {
        if (bridgeClass != null) return true
        val resolved = runCatching {
            val clazz = Class.forName(EngineStatus.GOMOBILE_CLASS_NAME)
            val init = clazz.getMethod("rcloneInitialize")
            val rpc = clazz.getMethod("rcloneRPC", String::class.java, String::class.java)
            val fin = clazz.getMethod("rcloneFinalize")
            bridgeClass = clazz
            initMethod = init
            rpcMethod = rpc
            finalizeMethod = fin

            // Optional KiwaSync env shim methods (verified strictly by build-librclone.sh)
            setEnvMethod = runCatching {
                clazz.getMethod("rcloneSetEnv", String::class.java, String::class.java)
            }.getOrNull()
            setConfigPathMethod = runCatching {
                clazz.getMethod("rcloneSetConfigPath", String::class.java)
            }.getOrNull()
            setConfigPasswordMethod = runCatching {
                clazz.getMethod("rcloneSetConfigPassword", String::class.java)
            }.getOrNull()
            clearConfigPasswordMethod = runCatching {
                clazz.getMethod("rcloneClearConfigPassword")
            }.getOrNull()
            true
        }.getOrDefault(false)

        if (!resolved) {
            _status.value = EngineStatus.NotBundled()
        } else if (_status.value is EngineStatus.NotBundled) {
            _status.value = EngineStatus.Uninitialized
        }
        return resolved
    }

    private fun invokeRpcLocked(method: String, inputJson: String): RcCallResult {
        val rpc = requireNotNull(rpcMethod) { "rcloneRPC no disponible" }
        val resultObj = requireNotNull(rpc.invoke(null, method, inputJson)) {
            "Resultado nulo desde rcloneRPC($method)"
        }
        val statusGetter = resultObj.javaClass.getMethod("getStatus")
        val outputGetter = resultObj.javaClass.getMethod("getOutput")
        val code = (statusGetter.invoke(resultObj) as? Long)?.toInt()
            ?: (statusGetter.invoke(resultObj) as? Int)
            ?: 500
        val output = (outputGetter.invoke(resultObj) as? String).orEmpty()
        return RcCallResult(status = code, outputJson = output)
    }

    private fun logSafe(level: String, message: String) {
        logCallback?.invoke(level, LogSanitizer.sanitize(message))
    }
}
