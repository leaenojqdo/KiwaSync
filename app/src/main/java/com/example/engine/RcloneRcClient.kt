package com.example.engine

import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject

@Immutable
data class RcloneVersionInfo(
    val version: String,
    val os: String,
    val arch: String,
    val goVersion: String,
)

@Immutable
data class RcloneProviderExample(
    val value: String,
    val help: String,
    val provider: String = "",
)

@Immutable
data class RcloneProviderOption(
    val name: String,
    val help: String,
    val defaultStr: String,
    val required: Boolean,
    val isPassword: Boolean,
    val advanced: Boolean,
    val type: String,
    val examples: List<Pair<String, String>>,
    val exclusive: Boolean = false,
    val fieldName: String = name,
    val hiddenFromConfigurator: Boolean = false,
    val valueStr: String = "",
    val groups: String = "",
    val provider: String = "",
    val shortOpt: String = "",
    val noPrefix: Boolean = false,
    val sensitive: Boolean = false,
    val global: Boolean = false,
    val executable: Boolean = false,
    val isPath: Boolean = false,
    val written: Boolean = false,
    val hideMask: Int = 0,
    val defaultJson: String? = null,
    val valueJson: String? = null,
    val detailedExamples: List<RcloneProviderExample> = emptyList(),
    val rawJson: String = "",
)

@Immutable
data class RcloneProvider(
    val name: String,
    val prefix: String,
    val description: String,
    val options: List<RcloneProviderOption>,
    val hiddenFromConfigurator: Boolean = false,
    val hideMask: Int = 0,
    val aliases: List<String> = emptyList(),
    val commandHelpJson: String = "",
    val metadataInfoJson: String? = null,
    val overviewJson: String = "",
    val rawJson: String = "",
)

@Immutable
data class ConfigWizardResponse(
    val state: String,
    val option: RcloneProviderOption?,
    val error: String,
)

@Immutable
data class OAuthServerStatus(
    val running: Boolean,
    val status: String,
    val authUrl: String?,
)

@Immutable
data class FsInfo(
    val name: String,
    val root: String,
    val hashes: List<String>,
    val features: Set<String>,
)

@Immutable
data class RemoteQuota(
    val totalBytes: Long?,
    val usedBytes: Long?,
    val freeBytes: Long?,
    val trashedBytes: Long?,
)

@Immutable
data class RemoteEntry(
    val path: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val modTime: String,
    val isDir: Boolean,
    val hashes: Map<String, String>,
)

@Immutable
data class RcJobHandle(
    val jobId: Long,
    val group: String?,
)

@Immutable
data class RcJobStatus(
    val id: Long,
    val finished: Boolean,
    val success: Boolean,
    val error: String,
    val durationSeconds: Double,
    val outputJson: String,
)

@Immutable
data class CoreStats(
    val bytes: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Double,
    val transfers: Int,
    val totalTransfers: Int,
    val checks: Int,
    val errors: Int,
    val etaSeconds: Long?,
    val deletes: Int = 0,
    val deletedDirs: Int = 0,
)

/**
 * Strongly typed Kotlin client for official rclone Remote Control (RC) JSON API.
 * Never fabricates data: every failure returns [Result.failure] with sanitized details.
 */
class RcloneRcClient(
    private val engine: RcloneEngine,
) {
    suspend fun getVersion(): Result<RcloneVersionInfo> = rpcJson("core/version", JSONObject()).mapCatching { obj ->
        RcloneVersionInfo(
            version = obj.optString("version"),
            os = obj.optString("os"),
            arch = obj.optString("arch"),
            goVersion = obj.optString("goVersion"),
        )
    }

    suspend fun listProviders(): Result<List<RcloneProvider>> = rpcJson("config/providers", JSONObject()).mapCatching { obj ->
        val arr = obj.optJSONArray("providers") ?: JSONArray()
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val optsArr = p.optJSONArray("Options") ?: JSONArray()
                val opts = buildList(optsArr.length()) {
                    for (j in 0 until optsArr.length()) {
                        val option = parseOption(optsArr.getJSONObject(j))
                        // rclone Hide is a bit mask: bit 2 hides an option from configurators.
                        if (!option.hiddenFromConfigurator) add(option)
                    }
                }
                // Hide uses the same visibility bit mask as backend options.
                if ((p.optInt("Hide", 0) and 2) == 0) {
                    add(
                        RcloneProvider(
                            name = p.optString("Name"),
                            prefix = p.optString("Prefix"),
                            description = p.optString("Description"),
                            options = opts,
                            hideMask = p.optInt("Hide", 0),
                            aliases = p.optJSONArray("Aliases").toStringList(),
                            commandHelpJson = p.optJSONArray("CommandHelp")?.toString().orEmpty(),
                            metadataInfoJson = p.opt("MetadataInfo")?.takeUnless { it == JSONObject.NULL }?.toString(),
                            overviewJson = p.optJSONObject("Overview")?.toString().orEmpty(),
                            rawJson = p.toString(),
                        ),
                    )
                }
            }
        }.sortedBy { it.name.lowercase() }
    }

    suspend fun listRemotes(): Result<List<String>> = rpcJson("config/listremotes", JSONObject()).mapCatching { obj ->
        val arr = obj.optJSONArray("remotes") ?: JSONArray()
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                add(arr.getString(i))
            }
        }.sorted()
    }

    suspend fun dumpConfig(): Result<Map<String, Map<String, String>>> = rpcJson("config/dump", JSONObject()).mapCatching { obj ->
        buildMap {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val remoteName = keys.next()
                val inner = obj.optJSONObject(remoteName) ?: continue
                put(remoteName, jsonObjectToStringMap(inner))
            }
        }
    }

    suspend fun getRemoteConfig(name: String): Result<Map<String, String>> =
        rpcJson("config/get", JSONObject().put("name", name)).mapCatching { jsonObjectToStringMap(it) }

    suspend fun createRemote(
        name: String,
        type: String,
        parameters: Map<String, String>,
        nonInteractive: Boolean = true,
        state: String? = null,
        result: String? = null,
    ): Result<ConfigWizardResponse> {
        val paramsJson = JSONObject().apply {
            parameters.forEach { (k, v) -> put(k, v) }
        }
        val opt = buildUpdateRemoteOpt(
            nonInteractive = nonInteractive,
            all = false,
            state = state,
            result = result,
        )
        val body = JSONObject()
            .put("name", name)
            .put("type", type)
            .put("parameters", paramsJson)
            .put("opt", opt)
        return rpcJson("config/create", body).mapCatching(::parseWizardResponse)
    }

    suspend fun updateRemote(
        name: String,
        parameters: Map<String, String>,
        nonInteractive: Boolean = true,
        all: Boolean = false,
        state: String? = null,
        result: String? = null,
    ): Result<ConfigWizardResponse> {
        val paramsJson = JSONObject().apply {
            parameters.forEach { (k, v) -> put(k, v) }
        }
        val opt = buildUpdateRemoteOpt(
            nonInteractive = nonInteractive,
            all = all,
            state = state,
            result = result,
        )
        val body = JSONObject()
            .put("name", name)
            .put("parameters", paramsJson)
            .put("opt", opt)
        return rpcJson("config/update", body).mapCatching(::parseWizardResponse)
    }

    suspend fun getOAuthStatus(): Result<OAuthServerStatus> =
        rpcJson("config/oauthstatus", JSONObject()).mapCatching { obj ->
            val status = obj.optString("status").ifBlank { "stopped" }
            val authUrl = obj.optString("authUrl").takeIf { it.isNotBlank() }
            OAuthServerStatus(
                running = status.equals("running", ignoreCase = true),
                status = status,
                authUrl = authUrl,
            )
        }

    suspend fun stopOAuth(): Result<Unit> =
        rpcJson("config/oauthstop", JSONObject()).map { }

    private fun buildUpdateRemoteOpt(
        nonInteractive: Boolean,
        all: Boolean,
        state: String?,
        result: String?,
    ): JSONObject = JSONObject().apply {
        put("nonInteractive", nonInteractive)
        if (all) put("all", true)
        if (!state.isNullOrEmpty()) {
            // rclone fs/config UpdateRemoteOpt requires continue, state, and result inside "opt".
            put("continue", true)
            put("state", state)
            if (result != null) put("result", result)
        }
    }

    suspend fun deleteRemote(name: String): Result<Unit> =
        rpcJson("config/delete", JSONObject().put("name", name)).map { }

    suspend fun fsInfo(fs: String): Result<FsInfo> =
        rpcJson("operations/fsinfo", JSONObject().put("fs", normalizeFs(fs))).mapCatching { obj ->
            val hashesArr = obj.optJSONArray("Hashes") ?: JSONArray()
            val hashes = buildList(hashesArr.length()) {
                for (i in 0 until hashesArr.length()) add(hashesArr.getString(i))
            }
            val featuresObj = obj.optJSONObject("Features") ?: JSONObject()
            val features = buildSet {
                val keys = featuresObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (featuresObj.optBoolean(key, false)) add(key)
                }
            }
            FsInfo(
                name = obj.optString("Name"),
                root = obj.optString("Root"),
                hashes = hashes,
                features = features,
            )
        }

    suspend fun about(fs: String): Result<RemoteQuota> =
        rpcJson("operations/about", JSONObject().put("fs", normalizeFs(fs))).mapCatching { obj ->
            RemoteQuota(
                totalBytes = obj.optNullableLong("total"),
                usedBytes = obj.optNullableLong("used"),
                freeBytes = obj.optNullableLong("free"),
                trashedBytes = obj.optNullableLong("trashed"),
            )
        }

    suspend fun list(
        fs: String,
        remotePath: String = "",
        recursive: Boolean = false,
        showHash: Boolean = false,
    ): Result<List<RemoteEntry>> {
        val opt = JSONObject()
            .put("recurse", recursive)
            .put("showHash", showHash)
        val body = JSONObject()
            .put("fs", normalizeFs(fs))
            .put("remote", remotePath.trimStart('/'))
            .put("opt", opt)
        return rpcJson("operations/list", body).mapCatching { obj ->
            val arr = obj.optJSONArray("list") ?: JSONArray()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) add(parseEntry(arr.getJSONObject(i)))
            }.sortedWith(compareByDescending<RemoteEntry> { it.isDir }.thenBy { it.name.lowercase() })
        }
    }

    suspend fun stat(
        fs: String,
        remotePath: String,
        showHash: Boolean = true,
    ): Result<RemoteEntry?> {
        val body = JSONObject()
            .put("fs", normalizeFs(fs))
            .put("remote", remotePath.trimStart('/'))
            .put("opt", JSONObject().put("showHash", showHash))
        return rpcJson("operations/stat", body).mapCatching { obj ->
            if (obj.isNull("item")) null else parseEntry(obj.getJSONObject("item"))
        }
    }

    suspend fun mkdir(fs: String, remotePath: String): Result<Unit> =
        rpcJson(
            "operations/mkdir",
            JSONObject()
                .put("fs", normalizeFs(fs))
                .put("remote", remotePath.trimStart('/')),
        ).map { }

    suspend fun copyFile(
        srcFs: String,
        srcRemote: String,
        dstFs: String,
        dstRemote: String,
        async: Boolean = false,
        group: String? = null,
    ): Result<RcJobHandle> {
        val body = JSONObject()
            .put("srcFs", srcFs)
            .put("srcRemote", srcRemote.trimStart('/'))
            .put("dstFs", dstFs)
            .put("dstRemote", dstRemote.trimStart('/'))
            .put("_async", async)
        if (!group.isNullOrBlank()) body.put("_group", group)
        return rpcJson("operations/copyfile", body).mapCatching { obj ->
            RcJobHandle(jobId = obj.optLong("jobid", -1L), group = group)
        }
    }

    suspend fun moveFile(
        srcFs: String,
        srcRemote: String,
        dstFs: String,
        dstRemote: String,
    ): Result<Unit> = rpcJson(
        "operations/movefile",
        JSONObject()
            .put("srcFs", srcFs)
            .put("srcRemote", srcRemote.trimStart('/'))
            .put("dstFs", dstFs)
            .put("dstRemote", dstRemote.trimStart('/')),
    ).map { }

    suspend fun deleteFile(fs: String, remotePath: String): Result<Unit> =
        rpcJson(
            "operations/deletefile",
            JSONObject()
                .put("fs", normalizeFs(fs))
                .put("remote", remotePath.trimStart('/')),
        ).map { }

    suspend fun purge(fs: String, remotePath: String): Result<Unit> =
        rpcJson(
            "operations/purge",
            JSONObject()
                .put("fs", normalizeFs(fs))
                .put("remote", remotePath.trimStart('/')),
        ).map { }

    suspend fun copyDir(
        srcFs: String,
        dstFs: String,
        dryRun: Boolean = false,
        group: String? = null,
        async: Boolean = true,
    ): Result<RcJobHandle> {
        val body = JSONObject()
            .put("srcFs", srcFs)
            .put("dstFs", dstFs)
            .put("_async", async)
        if (!group.isNullOrBlank()) body.put("_group", group)
        if (dryRun) body.put("_config", JSONObject().put("DryRun", true))
        return rpcJson("sync/copy", body).mapCatching { obj ->
            RcJobHandle(jobId = obj.optLong("jobid", -1L), group = group)
        }
    }

    suspend fun syncDir(
        srcFs: String,
        dstFs: String,
        dryRun: Boolean,
        maxDelete: Int = 50,
        group: String? = null,
        async: Boolean = true,
    ): Result<RcJobHandle> {
        val cfg = JSONObject()
            .put("DryRun", dryRun)
            .put("MaxDelete", maxDelete)
        val body = JSONObject()
            .put("srcFs", srcFs)
            .put("dstFs", dstFs)
            .put("_config", cfg)
            .put("_async", async)
        if (!group.isNullOrBlank()) body.put("_group", group)
        return rpcJson("sync/sync", body).mapCatching { obj ->
            RcJobHandle(jobId = obj.optLong("jobid", -1L), group = group)
        }
    }

    suspend fun getJobStatus(jobId: Long): Result<RcJobStatus> =
        rpcJson("job/status", JSONObject().put("jobid", jobId)).mapCatching { obj ->
            RcJobStatus(
                id = obj.optLong("id", jobId),
                finished = obj.optBoolean("finished", false),
                success = obj.optBoolean("success", false),
                error = obj.optString("error"),
                durationSeconds = obj.optDouble("duration", 0.0),
                outputJson = obj.optJSONObject("output")?.toString().orEmpty(),
            )
        }

    suspend fun stopJob(jobId: Long): Result<Unit> =
        rpcJson("job/stop", JSONObject().put("jobid", jobId)).map { }

    suspend fun getCoreStats(group: String? = null): Result<CoreStats> {
        val body = JSONObject()
        if (!group.isNullOrBlank()) body.put("group", group)
        return rpcJson("core/stats", body).mapCatching { obj ->
            CoreStats(
                bytes = obj.optLong("bytes", 0L),
                totalBytes = obj.optLong("totalBytes", 0L),
                speedBytesPerSec = obj.optDouble("speed", 0.0),
                transfers = obj.optInt("transfers", 0),
                totalTransfers = obj.optInt("totalTransfers", 0),
                checks = obj.optInt("checks", 0),
                errors = obj.optInt("errors", 0),
                etaSeconds = obj.optNullableLong("eta"),
                deletes = obj.optInt("deletes", 0),
                deletedDirs = obj.optInt("deletedDirs", 0),
            )
        }
    }

    suspend fun setRuntimeOptions(
        transfers: Int? = null,
        bwLimit: String? = null,
        logLevel: String? = null,
    ): Result<Unit> {
        val main = JSONObject()
        if (transfers != null) main.put("Transfers", transfers.coerceIn(1, 8))
        if (bwLimit != null) main.put("BwLimit", bwLimit)
        if (logLevel != null) main.put("LogLevel", logLevel)
        if (main.length() == 0) return Result.success(Unit)
        return rpcJson("options/set", JSONObject().put("main", main)).map { }
    }

    private suspend fun rpcJson(method: String, body: JSONObject): Result<JSONObject> {
        val raw = engine.callRpc(method, body.toString())
        return raw.fold(
            onSuccess = { res ->
                if (!res.isSuccess) {
                    Result.failure(RcloneRpcException(res.status, res.extractErrorMessage()))
                } else {
                    runCatching {
                        if (res.outputJson.isBlank()) JSONObject() else JSONObject(res.outputJson)
                    }
                }
            },
            onFailure = { Result.failure(it) },
        )
    }

    private fun parseOption(obj: JSONObject): RcloneProviderOption {
        val exArr = obj.optJSONArray("Examples") ?: JSONArray()
        val detailedExamples = buildList(exArr.length()) {
            for (i in 0 until exArr.length()) {
                val ex = exArr.getJSONObject(i)
                add(
                    RcloneProviderExample(
                        value = ex.optString("Value"),
                        help = ex.optString("Help"),
                        provider = ex.optString("Provider"),
                    ),
                )
            }
        }
        val examples = detailedExamples.map { it.value to it.help }
        return RcloneProviderOption(
            name = obj.optString("Name"),
            help = obj.optString("Help"),
            defaultStr = obj.optString("DefaultStr"),
            required = obj.optBoolean("Required", false),
            isPassword = obj.optBoolean("IsPassword", false),
            advanced = obj.optBoolean("Advanced", false),
            type = obj.optString("Type", "string"),
            examples = examples,
            exclusive = obj.optBoolean("Exclusive", false),
            fieldName = obj.optString("FieldName").ifBlank { obj.optString("Name") },
            hiddenFromConfigurator = (obj.optInt("Hide", 0) and 2) != 0,
            // ValueStr is the round-trippable value. DefaultStr is display-only and may be rounded.
            valueStr = obj.optString("ValueStr").takeIf { it.isNotEmpty() }
                ?: obj.opt("Value")?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty()
                    .ifEmpty { obj.opt("Default")?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty() },
            groups = obj.optString("Groups"),
            provider = obj.optString("Provider"),
            shortOpt = obj.optString("ShortOpt"),
            noPrefix = obj.optBoolean("NoPrefix", false),
            sensitive = obj.optBoolean("Sensitive", false),
            global = obj.optBoolean("Global", false),
            executable = obj.optBoolean("Exec", false),
            isPath = obj.optBoolean("IsPath", false),
            written = obj.optBoolean("Written", false),
            hideMask = obj.optInt("Hide", 0),
            defaultJson = obj.opt("Default")?.takeUnless { it == JSONObject.NULL }?.toString(),
            valueJson = obj.opt("Value")?.takeUnless { it == JSONObject.NULL }?.toString(),
            detailedExamples = detailedExamples,
            rawJson = obj.toString(),
        )
    }

    private fun parseWizardResponse(obj: JSONObject): ConfigWizardResponse {
        val option = if (obj.has("Option") && !obj.isNull("Option")) {
            parseOption(obj.getJSONObject("Option"))
        } else {
            null
        }
        return ConfigWizardResponse(
            state = obj.optString("State"),
            option = option,
            error = obj.optString("Error"),
        )
    }

    private fun parseEntry(obj: JSONObject): RemoteEntry {
        val hashesObj = obj.optJSONObject("Hashes")
        val hashes = if (hashesObj != null) jsonObjectToStringMap(hashesObj) else emptyMap()
        return RemoteEntry(
            path = obj.optString("Path"),
            name = obj.optString("Name"),
            size = obj.optLong("Size", 0L),
            mimeType = obj.optString("MimeType"),
            modTime = obj.optString("ModTime"),
            isDir = obj.optBoolean("IsDir", false),
            hashes = hashes,
        )
    }

    private fun jsonObjectToStringMap(obj: JSONObject): Map<String, String> = buildMap {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            put(k, obj.opt(k)?.toString().orEmpty())
        }
    }

    private fun JSONArray?.toStringList(): List<String> {
        val array = this ?: return emptyList()
        return buildList(array.length()) {
            for (index in 0 until array.length()) add(array.optString(index))
        }
    }

    private fun JSONObject.optNullableLong(key: String): Long? =
        if (!has(key) || isNull(key)) null else optLong(key)

    companion object {
        fun normalizeFs(fs: String): String =
            if (fs.contains(":") || fs.startsWith("/")) fs else "$fs:"
    }
}

class RcloneRpcException(
    val statusCode: Int,
    override val message: String,
) : RuntimeException("rclone RC HTTP $statusCode: $message")
