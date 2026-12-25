package com.example.core.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus
    data class UpToDate(val currentVersion: String) : UpdateStatus
    data class Available(
        val currentVersion: String,
        val latestVersion: String,
        val releaseNotes: String,
        val releaseUrl: String,
        val apkDownloadUrl: String?,
        val apkFileName: String?,
        val apkSizeBytes: Long?,
    ) : UpdateStatus

    data class Downloading(val progressPercent: Int) : UpdateStatus
    data class ReadyToInstall(val apkFile: File, val version: String) : UpdateStatus
    data class Error(val message: String) : UpdateStatus
}

@Immutable
data class SemanticVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<SemanticVersion> {
    override fun compareTo(other: SemanticVersion): Int =
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

    companion object {
        fun parse(raw: String): SemanticVersion? {
            val match = Regex("""(\d+)\.(\d+)\.(\d+)""").find(raw) ?: return null
            return SemanticVersion(
                match.groupValues[1].toInt(),
                match.groupValues[2].toInt(),
                match.groupValues[3].toInt(),
            )
        }
    }
}

/**
 * Checks official GitHub Releases of KiwaSync (`leaenojqdo/KiwaSync`).
 * Never downloads or executes standalone `.so` libraries at runtime — updates always produce
 * an official APK installed through Android's system package installer with user confirmation.
 */
class UpdateChecker(
    private val context: Context,
    private val githubRepo: String = BuildConfig.GITHUB_REPO,
    private val currentVersion: String = BuildConfig.VERSION_NAME,
) {
    private val httpClient = OkHttpClient.Builder().build()

    suspend fun checkLatestRelease(): UpdateStatus = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("https://api.github.com/repos/$githubRepo/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "KiwaSync/$currentVersion")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (response.code == 404) {
                    return@withContext UpdateStatus.UpToDate(currentVersion)
                }
                if (!response.isSuccessful) {
                    return@withContext UpdateStatus.Error("GitHub API respondió HTTP ${response.code}")
                }
                val body = response.body?.string().orEmpty()
                val json = JSONObject(body)
                if (json.optBoolean("draft") || json.optBoolean("prerelease")) {
                    return@withContext UpdateStatus.UpToDate(currentVersion)
                }
                val tag = json.optString("tag_name")
                val notes = json.optString("body")
                val htmlUrl = json.optString("html_url")
                val assets = json.optJSONArray("assets") ?: JSONArray()

                val apkAsset = pickPreferredApk(assets)
                val currentSem = SemanticVersion.parse(currentVersion)
                val latestSem = SemanticVersion.parse(tag)

                if (latestSem != null && currentSem != null && latestSem > currentSem) {
                    UpdateStatus.Available(
                        currentVersion = currentVersion,
                        latestVersion = tag,
                        releaseNotes = notes,
                        releaseUrl = htmlUrl,
                        apkDownloadUrl = apkAsset?.optString("browser_download_url"),
                        apkFileName = apkAsset?.optString("name"),
                        apkSizeBytes = apkAsset?.optLong("size"),
                    )
                } else {
                    UpdateStatus.UpToDate(currentVersion)
                }
            }
        }.getOrElse { error ->
            UpdateStatus.Error("No se pudo comprobar actualizaciones: ${error.message ?: "error de red"}")
        }
    }

    suspend fun downloadApk(
        downloadUrl: String,
        fileName: String,
        expectedVersion: String,
        onProgress: (Int) -> Unit,
    ): UpdateStatus = withContext(Dispatchers.IO) {
        runCatching {
            val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            require(safeName.endsWith(".apk")) { "El artefacto no es un APK válido." }
            val uri = Uri.parse(downloadUrl)
            require(uri.scheme == "https" && (uri.host?.endsWith("github.com") == true || uri.host?.endsWith("githubusercontent.com") == true)) {
                "Origen de descarga no autorizado."
            }

            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            updatesDir.listFiles()?.forEach { it.delete() }
            val destFile = File(updatesDir, safeName)

            val request = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "KiwaSync/$currentVersion")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext UpdateStatus.Error("Error al descargar APK (HTTP ${response.code})")
                }
                val respBody = response.body ?: return@withContext UpdateStatus.Error("Respuesta vacía al descargar APK")
                val total = respBody.contentLength()
                var readTotal = 0L
                respBody.byteStream().use { input ->
                    FileOutputStream(destFile).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            readTotal += read
                            if (total > 0L) {
                                onProgress(((readTotal * 100L) / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
            }
            if (!destFile.exists() || destFile.length() == 0L) {
                return@withContext UpdateStatus.Error("El APK descargado está vacío.")
            }
            UpdateStatus.ReadyToInstall(destFile, expectedVersion)
        }.getOrElse { error ->
            UpdateStatus.Error("Descarga fallida: ${error.message}")
        }
    }

    fun launchSystemInstaller(apkFile: File): Result<Unit> = runCatching {
        if (!context.packageManager.canRequestPackageInstalls()) {
            val permIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(permIntent)
            throw IllegalStateException("Autoriza 'Instalar aplicaciones desconocidas' para KiwaSync y pulsa Instalar nuevamente.")
        }
        val contentUri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
    }

    private fun pickPreferredApk(assets: JSONArray): JSONObject? {
        var fallback: JSONObject? = null
        for (i in 0 until assets.length()) {
            val item = assets.getJSONObject(i)
            val name = item.optString("name").lowercase()
            if (!name.endsWith(".apk")) continue
            if (name.contains("release") && name.contains("arm64")) return item
            if (name.contains("release")) fallback = item
            if (fallback == null) fallback = item
        }
        return fallback
    }
}
