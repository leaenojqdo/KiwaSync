package com.example

import android.app.Application
import androidx.room.Room
import com.example.core.diagnostics.DeviceDiagnostics
import com.example.core.saf.SafStorageBridge
import com.example.core.security.ConfigVault
import com.example.core.security.LogSanitizer
import com.example.core.update.UpdateChecker
import com.example.data.db.DiagnosticLogEntity
import com.example.data.db.KiwaDatabase
import com.example.data.preferences.AppPreferencesRepository
import com.example.engine.EngineInitConfig
import com.example.engine.EngineStatus
import com.example.engine.LibrcloneEngine
import com.example.engine.RcloneEngine
import com.example.engine.RcloneRcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class KiwaSyncContainer(private val application: Application) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: KiwaDatabase = Room.databaseBuilder(
        application,
        KiwaDatabase::class.java,
        "kiwasync.db",
    ).fallbackToDestructiveMigration(false).build()

    val preferencesRepository = AppPreferencesRepository(application)
    val configVault = ConfigVault(application)
    val safBridge = SafStorageBridge(application)
    val deviceDiagnostics = DeviceDiagnostics(application)
    val updateChecker = UpdateChecker(application)

    val rcloneEngine: RcloneEngine = LibrcloneEngine { level, message ->
        appScope.launch {
            runCatching {
                database.diagnosticLogDao().insert(
                    DiagnosticLogEntity(
                        level = level,
                        tag = "Engine",
                        sanitizedMessage = LogSanitizer.sanitize(message),
                    ),
                )
            }
        }
    }

    val rcClient = RcloneRcClient(rcloneEngine)

    suspend fun appendLog(level: String, tag: String, message: String) {
        runCatching {
            database.diagnosticLogDao().insert(
                DiagnosticLogEntity(
                    level = level,
                    tag = tag,
                    sanitizedMessage = LogSanitizer.sanitize(message),
                ),
            )
        }
    }

    suspend fun ensureEngineReady(): EngineStatus {
        val probe = rcloneEngine.probeAvailability()
        if (probe is EngineStatus.NotBundled || probe is EngineStatus.Ready) {
            return probe
        }
        val session = configVault.openSession().getOrElse { error ->
            return EngineStatus.Error(
                LogSanitizer.sanitize(error.message ?: "No se pudo abrir la bóveda cifrada."),
            )
        }
        return session.use { s ->
            val snapshot = deviceDiagnostics.captureSnapshot()
            val goMemLimitMb = (snapshot.totalRamMb / 4L).toInt().coerceIn(192, 512)
            rcloneEngine.initializeOnce(
                EngineInitConfig(
                    configFilePath = s.configFile.absolutePath,
                    tempDirPath = s.tempDir.absolutePath,
                    cacheDirPath = application.cacheDir.absolutePath,
                    configPassphrase = s.copyPassphrase(),
                    goMemLimitMb = goMemLimitMb,
                ),
            )
        }
    }
}

class KiwaSyncApplication : Application() {
    lateinit var container: KiwaSyncContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = KiwaSyncContainer(this)
    }
}
