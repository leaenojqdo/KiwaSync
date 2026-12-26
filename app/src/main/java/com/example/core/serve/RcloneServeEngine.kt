package com.example.core.serve

import com.example.core.security.LogSanitizer
import org.json.JSONArray
import org.json.JSONObject

data class StartedServeHandle(
    val id: String,
    val addr: String,
)

/**
 * Decoupled bridge for official rclone `serve/` RC endpoints.
 * Allows unit testing lifecycle transitions without simulating servers in production.
 */
interface RcloneServeEngine {
    suspend fun listSupportedTypes(): Result<Set<String>>
    suspend fun startServer(
        config: LocalServerConfig,
        passwordChars: CharArray?,
    ): Result<StartedServeHandle>
    suspend fun stopServer(serveId: String): Result<Unit>
    suspend fun stopAllServers(): Result<Unit>
    suspend fun listActiveServers(): Result<List<ActiveRcloneServeSummary>>
}

/**
 * Real implementation delegating exclusively to official rclone RC endpoints:
 * - `serve/types`
 * - `serve/start`
 * - `serve/stop`
 * - `serve/stopall`
 * - `serve/list`
 *
 * Never simulates a running server when `librclone.aar` is absent or lacks `cmd/serve` imports.
 */
class LibrcloneServeEngine(
    private val engine: com.example.engine.RcloneEngine,
) : RcloneServeEngine {

    override suspend fun listSupportedTypes(): Result<Set<String>> =
        rpcJson("serve/types", JSONObject()).mapCatching { obj ->
            val arr = obj.optJSONArray("types") ?: JSONArray()
            buildSet(arr.length()) {
                for (i in 0 until arr.length()) {
                    val value = arr.optString(i).trim().lowercase()
                    if (value.isNotEmpty()) add(value)
                }
            }
        }

    override suspend fun startServer(
        config: LocalServerConfig,
        passwordChars: CharArray?,
    ): Result<StartedServeHandle> {
        val params = try {
            ServeTargetBuilder.buildServeStartParams(config, passwordChars).getOrElse { err ->
                return Result.failure(err)
            }
        } finally {
            passwordChars?.fill('\u0000')
        }

        return rpcJson("serve/start", params).mapCatching { obj ->
            val id = obj.optString("id")
            val addr = obj.optString("addr")
            check(id.isNotBlank()) { "rclone serve/start no devolvió un identificador de instancia." }
            StartedServeHandle(id = id, addr = addr)
        }.onSuccess {
            // Clear sensitive key from JSON reference immediately after RPC returns.
            params.remove("pass")
        }.onFailure {
            params.remove("pass")
        }
    }

    override suspend fun stopServer(serveId: String): Result<Unit> =
        rpcJson("serve/stop", JSONObject().put("id", serveId)).map { }

    override suspend fun stopAllServers(): Result<Unit> =
        rpcJson("serve/stopall", JSONObject()).map { }

    override suspend fun listActiveServers(): Result<List<ActiveRcloneServeSummary>> =
        rpcJson("serve/list", JSONObject()).mapCatching { obj ->
            val arr = obj.optJSONArray("list") ?: JSONArray()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val params = item.optJSONObject("params")
                    add(
                        ActiveRcloneServeSummary(
                            id = item.optString("id"),
                            type = params?.optString("type").orEmpty(),
                            addr = item.optString("addr"),
                            // Deliberately extract ONLY `fs` — never copy `pass` or raw params!
                            fsTarget = params?.optString("fs").orEmpty(),
                        ),
                    )
                }
            }
        }

    private suspend fun rpcJson(method: String, body: JSONObject): Result<JSONObject> {
        val raw = engine.callRpc(method, body.toString())
        return raw.fold(
            onSuccess = { res ->
                if (!res.isSuccess) {
                    val sanitized = LogSanitizer.sanitize(res.extractErrorMessage())
                    val friendly = if (res.status == 404 || sanitized.contains("didn't find section", ignoreCase = true) || sanitized.contains("couldn't find method", ignoreCase = true)) {
                        "El motor librclone.aar incluido no tiene registrados los endpoints '$method'. Recompila el AAR con kiwasync_env.go actualizado."
                    } else {
                        sanitized
                    }
                    Result.failure(com.example.engine.RcloneRpcException(res.status, friendly))
                } else {
                    runCatching {
                        if (res.outputJson.isBlank()) JSONObject() else JSONObject(res.outputJson)
                    }
                }
            },
            onFailure = { err ->
                Result.failure(
                    IllegalStateException(LogSanitizer.sanitize(err.message ?: "Error al invocar $method"), err),
                )
            },
        )
    }
}
