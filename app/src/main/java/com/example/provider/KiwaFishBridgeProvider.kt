package com.example.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.SystemClock
import com.example.KiwaSyncApplication
import org.json.JSONArray
import org.json.JSONObject

/**
 * Private-by-caller-identity IPC surface for KiwaFish.
 *
 * This is deliberately separate from DocumentsProvider: KiwaSync's SAF contract remains
 * unchanged. Only the exact KiwaFish package UID may obtain active loopback endpoints
 * and their transient Authorization headers. No credential is persisted or logged here.
 */
class KiwaFishBridgeProvider : ContentProvider() {
    private data class CachedDirectory(val fetchedAtMs: Long, val entries: List<SafRemoteEntry>)

    private val directoryCacheLock = Any()
    private val directoryCache = LinkedHashMap<String, CachedDirectory>()

    override fun onCreate(): Boolean = context != null

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceKiwaFishCaller()
        val app = context?.applicationContext as? KiwaSyncApplication
            ?: throw IllegalStateException("KiwaSync todavía no está inicializado.")
        val backend = app.container.safDocumentBackend
        val argsBundle = extras ?: Bundle()

        return when (method) {
            METHOD_LIST_SERVERS -> {
                val result = JSONArray()
                for (server in backend.listKiwaFishRemoteServers()) {
                    result.put(
                        JSONObject()
                            .put("id", server.id)
                            .put("name", server.name)
                            .put("protocol", server.protocol)
                            .put("active", server.active)
                            .put("baseUrl", server.baseUrl ?: JSONObject.NULL)
                            .put("authorization", server.authorization ?: JSONObject.NULL),
                    )
                }
                Bundle().apply { putString(KEY_SERVERS_JSON, result.toString()) }
            }
            METHOD_LIST_CHILDREN -> {
                val serverId = argsBundle.getString(KEY_SERVER_ID).orEmpty()
                val relativePath = argsBundle.getString(KEY_RELATIVE_PATH).orEmpty()
                val offset = argsBundle.getInt(KEY_OFFSET, 0).coerceAtLeast(0)
                val limit = argsBundle.getInt(KEY_LIMIT, DEFAULT_PAGE_SIZE).coerceIn(1, MAX_PAGE_SIZE)
                // C# asks for consecutive Binder-sized pages. Reuse one upstream
                // directory listing across those calls instead of issuing a fresh
                // WebDAV PROPFIND/HTTP listing for every page.
                val cacheKey = serverId + "\\u0000" + relativePath
                val entries = synchronized(directoryCacheLock) {
                    val now = SystemClock.elapsedRealtime()
                    val cached = directoryCache[cacheKey]
                    if (cached != null && now - cached.fetchedAtMs <= DIRECTORY_CACHE_TTL_MS) {
                        cached.entries
                    } else {
                        val loaded = backend.listRemoteChildren(serverId, relativePath).toList()
                        val fetchedAt = SystemClock.elapsedRealtime()
                        directoryCache[cacheKey] = CachedDirectory(fetchedAt, loaded)
                        val iterator = directoryCache.entries.iterator()
                        while (iterator.hasNext()) {
                            if (fetchedAt - iterator.next().value.fetchedAtMs > DIRECTORY_CACHE_TTL_MS) {
                                iterator.remove()
                            }
                        }
                        while (directoryCache.size > MAX_CACHED_DIRECTORIES) {
                            val oldestKey = directoryCache.minByOrNull { it.value.fetchedAtMs }?.key ?: break
                            directoryCache.remove(oldestKey)
                        }
                        loaded
                    }
                }
                val page = entries.drop(offset).take(limit)
                val result = JSONArray()
                page.forEach { entry -> result.put(entryToJson(entry)) }
                Bundle().apply {
                    putString(KEY_ENTRIES_JSON, result.toString())
                    putBoolean(KEY_HAS_MORE, offset + page.size < entries.size)
                    putInt(KEY_NEXT_OFFSET, offset + page.size)
                }
            }
            METHOD_STAT_ENTRY -> {
                val serverId = argsBundle.getString(KEY_SERVER_ID).orEmpty()
                val relativePath = argsBundle.getString(KEY_RELATIVE_PATH).orEmpty()
                val entry = backend.statRemoteEntry(serverId, relativePath)
                Bundle().apply { putString(KEY_ENTRY_JSON, entryToJson(entry).toString()) }
            }
            METHOD_GET_ENDPOINT -> {
                val serverId = argsBundle.getString(KEY_SERVER_ID).orEmpty()
                val server = backend.resolveKiwaFishEndpoint(serverId)
                val endpoint = JSONObject()
                    .put("id", server.id)
                    .put("name", server.name)
                    .put("protocol", server.protocol)
                    .put("active", server.active)
                    .put("baseUrl", server.baseUrl ?: JSONObject.NULL)
                    .put("authorization", server.authorization ?: JSONObject.NULL)
                Bundle().apply { putString(KEY_ENDPOINT_JSON, endpoint.toString()) }
            }
            else -> throw IllegalArgumentException("Método IPC no compatible.")
        }
    }

    private fun entryToJson(entry: SafRemoteEntry): JSONObject =
        JSONObject()
            .put("name", entry.name)
            .put("relativePath", entry.relativePath)
            .put("isDirectory", entry.isDir)
            .put("size", entry.sizeBytes)
            .put("lastModified", entry.lastModifiedMs)
            .put("mimeType", entry.mimeType)

    private fun enforceKiwaFishCaller() {
        val ctx = context ?: throw IllegalStateException("Provider sin contexto.")
        val callerUid = Binder.getCallingUid()
        val packages = ctx.packageManager.getPackagesForUid(callerUid).orEmpty()
        if (packages.size != 1 || packages[0] != KIWA_FISH_PACKAGE) {
            throw SecurityException("Solo KiwaFish puede consultar este proveedor.")
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "com.aistudio.kiwasync.kwrcln.kiwafish"
        const val METHOD_LIST_SERVERS = "listServers"
        const val METHOD_LIST_CHILDREN = "listChildren"
        const val METHOD_STAT_ENTRY = "statEntry"
        const val METHOD_GET_ENDPOINT = "getEndpoint"
        const val KEY_ENDPOINT_JSON = "endpoint_json"
        const val KEY_SERVERS_JSON = "servers_json"
        const val KEY_ENTRIES_JSON = "entries_json"
        const val KEY_ENTRY_JSON = "entry_json"
        const val KEY_SERVER_ID = "server_id"
        const val KEY_RELATIVE_PATH = "relative_path"
        const val KEY_OFFSET = "offset"
        const val KEY_LIMIT = "limit"
        const val KEY_HAS_MORE = "has_more"
        const val KEY_NEXT_OFFSET = "next_offset"
        private const val DEFAULT_PAGE_SIZE = 200
        private const val MAX_PAGE_SIZE = 250
        private const val DIRECTORY_CACHE_TTL_MS = 5_000L
        private const val MAX_CACHED_DIRECTORIES = 64
        private const val KIWA_FISH_PACKAGE = "io.github.leaenojqdo.kiwafish"
    }
}
