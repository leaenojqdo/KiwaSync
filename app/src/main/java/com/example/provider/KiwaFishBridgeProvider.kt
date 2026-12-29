package com.example.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import com.example.KiwaSyncApplication
import com.example.core.serve.ServerProtocol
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
    override fun onCreate(): Boolean = context != null

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        enforceKiwaFishCaller()
        val app = context?.applicationContext as? KiwaSyncApplication
            ?: throw IllegalStateException("KiwaSync todavía no está inicializado.")
        val backend = app.container.safDocumentBackend
        val argsBundle = extras ?: Bundle()

        return when (method) {
            METHOD_LIST_ACTIVE_SERVERS -> {
                val result = JSONArray()
                for (root in backend.listActiveRoots()) {
                    if (root.protocol != ServerProtocol.HTTP && root.protocol != ServerProtocol.WEBDAV) continue
                    try {
                        val active = backend.resolveActiveServer(root.serverKey)
                        val endpoint = backend.resolveEndpoint(active)
                        val host = endpoint.baseHttpUrl.host
                        if (host != "127.0.0.1" && host != "::1") continue
                        result.put(
                            JSONObject()
                                .put("id", root.serverKey)
                                .put("name", root.title)
                                .put("protocol", root.protocol.rcloneType)
                                .put("baseUrl", endpoint.baseHttpUrl.toString())
                                .put("authorization", endpoint.authHeaderValue ?: JSONObject.NULL),
                        )
                    } catch (_: Exception) {
                        // Keep healthy servers visible; never expose remote details or secrets.
                    }
                }
                Bundle().apply { putString(KEY_SERVERS_JSON, result.toString()) }
            }
            METHOD_LIST_CHILDREN -> {
                val serverId = argsBundle.getString(KEY_SERVER_ID).orEmpty()
                val relativePath = argsBundle.getString(KEY_RELATIVE_PATH).orEmpty()
                val entries = backend.listRemoteChildren(serverId, relativePath)
                val result = JSONArray()
                entries.forEach { entry -> result.put(entryToJson(entry)) }
                Bundle().apply { putString(KEY_ENTRIES_JSON, result.toString()) }
            }
            METHOD_STAT_ENTRY -> {
                val serverId = extras.getString(KEY_SERVER_ID).orEmpty()
                val relativePath = extras.getString(KEY_RELATIVE_PATH).orEmpty()
                val entry = backend.statRemoteEntry(serverId, relativePath)
                Bundle().apply { putString(KEY_ENTRY_JSON, entryToJson(entry).toString()) }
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
        if (callerUid == Process.myUid()) return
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
        const val METHOD_LIST_ACTIVE_SERVERS = "listActiveServers"
        const val METHOD_LIST_CHILDREN = "listChildren"
        const val METHOD_STAT_ENTRY = "statEntry"
        const val KEY_SERVERS_JSON = "servers_json"
        const val KEY_ENTRIES_JSON = "entries_json"
        const val KEY_ENTRY_JSON = "entry_json"
        const val KEY_SERVER_ID = "server_id"
        const val KEY_RELATIVE_PATH = "relative_path"
        private const val KIWA_FISH_PACKAGE = "io.github.leaenojqdo.kiwafish"
    }
}
