package com.example.engine

import com.example.core.security.LogSanitizer
import java.lang.reflect.Method
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface EngineStatus {
    data class NotBundled(
        val expectedArtifact: String = "app/libs/librclone.aar",
        val expectedBridgeClass: String = GOMOBILE_CLASS_NAME,
    ) : EngineStatus

    data object Uninitialized : EngineStatus
    data object Initializing : EngineStatus
    data class Ready(val rcloneVersion: String) : EngineStatus
    data class Error(val message: String) : EngineStatus

    companion object {
        const val GOMOBILE_CLASS_NAME = "org.rclone.gomobile.Gomobile"
    }
}

data class RcCallResult(
    val status: Int,
    val outputJson: String,
)

/**
 * Decoupled contract isolating KiwaSync from the underlying native rclone bridge.
 * Etapa 1 checks real native availability without simulating responses;
 * Etapa 2 connects directly to the compiled `librclone.aar` via `LibrcloneEngine`.
 */
interface RcloneEngine {
    val status: StateFlow<EngineStatus>
    suspend fun probeAvailability(): EngineStatus
    suspend fun initialize(configFilePath: String): EngineStatus
    suspend fun callRpc(method: String, inputJson: String = "{}"): Result<RcCallResult>
    suspend fun shutdown()
}

class LibrcloneEngine : RcloneEngine {

    private val mutex = Mutex()
    private val _status = MutableStateFlow<EngineStatus>(EngineStatus.Uninitialized)
    override val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private var bridgeClass: Class<*>? = null
    private var initMethod: Method? = null
    private var rpcMethod: Method? = null
    private var finalizeMethod: Method? = null

    override suspend fun probeAvailability(): EngineStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            resolveBridgeLocked()
            _status.value
        }
    }

    override suspend fun initialize(configFilePath: String): EngineStatus = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!resolveBridgeLocked()) {
                return@withLock _status.value
            }
            _status.value = EngineStatus.Initializing
            runCatching {
                initMethod?.invoke(null)
                val versionRes = invokeRpcLocked("core/version", "{}")
                if (versionRes.status in 200..299) {
                    _status.value = EngineStatus.Ready(rcloneVersion = versionRes.outputJson)
                } else {
                    _status.value = EngineStatus.Error(
                        "core/version respondió HTTP ${versionRes.status}: ${LogSanitizer.sanitize(versionRes.outputJson)}",
                    )
                }
            }.getOrElse { error ->
                _status.value = EngineStatus.Error(
                    LogSanitizer.sanitize(error.message ?: "Fallo al inicializar librclone"),
                )
            }
            _status.value
        }
    }

    override suspend fun callRpc(method: String, inputJson: String): Result<RcCallResult> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (_status.value !is EngineStatus.Ready) {
                    return@withLock Result.failure(
                        IllegalStateException("Motor rclone no inicializado (${_status.value})"),
                    )
                }
                runCatching { invokeRpcLocked(method, inputJson) }
            }
        }

    override suspend fun shutdown() {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                runCatching { finalizeMethod?.invoke(null) }
                if (bridgeClass != null) {
                    _status.value = EngineStatus.Uninitialized
                }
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
}
