package com.example

import android.app.Application
import androidx.room.Room
import com.example.core.diagnostics.DeviceDiagnostics
import com.example.core.saf.SafStorageBridge
import com.example.core.security.ConfigVault
import com.example.core.security.LibrcloneConfigCrypto
import com.example.core.security.LogSanitizer
import com.example.core.security.RcloneConfigCrypto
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class KiwaSyncContainer(private val application: Application) {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: KiwaDatabase = Room.databaseBuilder(
        application,
        KiwaDatabase::class.java,
        "kiwasync.db",
    )
        .addMigrations(KiwaDatabase.MIGRATION_1_2, KiwaDatabase.MIGRATION_2_3)
        .fallbackToDestructiveMigration(false)
        .build()

    val preferencesRepository = AppPreferencesRepository(application)
    val configVault = ConfigVault(application)
    val activeTempRegistry = com.example.core.storage.ActiveTempFileRegistry()
    val cacheManager = com.example.core.storage.CacheManager(
        appTempDir = configVault.tempDir,
        cacheDir = application.cacheDir,
        activeRegistry = activeTempRegistry,
    )
    val rcloneConfigCrypto: RcloneConfigCrypto = LibrcloneConfigCrypto()
    val safBridge = SafStorageBridge(application)
    val deviceDiagnostics = DeviceDiagnostics(application)
    val updateChecker = UpdateChecker(application)

    private val _configRevision = MutableStateFlow(0)
    val configRevision: StateFlow<Int> = _configRevision.asStateFlow()

    val dlnaClientTracker = com.example.core.dlna.DlnaClientTracker()
    val dlnaDiagnosticProbe = com.example.core.dlna.DlnaDiagnosticProbe()

    val rcloneEngine: RcloneEngine = LibrcloneEngine { level, message ->
        dlnaClientTracker.observeEngineLog(message)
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

    private val serverCredentialStore = com.example.core.serve.ServerCredentialStore(
        com.example.core.security.AndroidKeystoreVaultCipher(
            keyAlias = "kiwasync_local_servers_key_v1",
        ),
    )

    val localServerRepository = com.example.core.serve.LocalServerRepository(
        dao = database.localServerDao(),
        credentialStore = serverCredentialStore,
    )

    val rcloneServeEngine: com.example.core.serve.RcloneServeEngine =
        com.example.core.serve.LibrcloneServeEngine(rcloneEngine)

    val localServerManager = com.example.core.serve.LocalServerManager(
        repository = localServerRepository,
        serveEngine = rcloneServeEngine,
        ensureEngineReady = ::ensureEngineReady,
        listConfiguredRemotes = { rcClient.listRemotes().map { it.toSet() } },
        logger = { level, message ->
            appScope.launch { appendLog(level, "Servers", message) }
        },
        activeWifiInterfaceProvider = {
            com.example.core.serve.NetworkAddressProvider.getActiveWifiInterface(application)
        },
        onActiveServersChanged = { activeList ->
            val dlnaActiveCount = activeList.count { it.protocol == com.example.core.serve.ServerProtocol.DLNA }
            if (dlnaActiveCount == 0) {
                dlnaClientTracker.clear()
            }
            val summary = activeList.joinToString(" · ") { it.boundAddress }.ifBlank { null }
            com.example.service.LocalServerService.syncForegroundState(
                context = application,
                activeCount = activeList.size,
                summaryText = summary,
                dlnaActiveCount = dlnaActiveCount,
            )
            com.example.provider.KiwaDocumentsProvider.notifyRootsChanged(application)
        },
    )

    val safDocumentBackend = com.example.provider.KiwaSafBackend(
        serverRepository = localServerRepository,
        serverManager = localServerManager,
    )

    fun notifyConfigChanged() {
        _configRevision.value = _configRevision.value + 1
    }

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

    suspend fun reloadEngineAfterConfigChange(): EngineStatus {
        val probe = rcloneEngine.probeAvailability()
        if (probe is EngineStatus.NotBundled) {
            notifyConfigChanged()
            return probe
        }
        val session = configVault.openSession().getOrElse { error ->
            return EngineStatus.Error(
                LogSanitizer.sanitize(error.message ?: "No se pudo abrir la bóveda cifrada."),
            )
        }
        val status = session.use { s ->
            val snapshot = deviceDiagnostics.captureSnapshot()
            val goMemLimitMb = (snapshot.totalRamMb / 4L).toInt().coerceIn(192, 512)
            rcloneEngine.reloadConfig(
                EngineInitConfig(
                    configFilePath = s.configFile.absolutePath,
                    tempDirPath = s.tempDir.absolutePath,
                    cacheDirPath = application.cacheDir.absolutePath,
                    configPassphrase = s.copyPassphrase(),
                    goMemLimitMb = goMemLimitMb,
                ),
            )
        }
        notifyConfigChanged()
        localServerManager.reconcileAfterConfigChange()
        return status
    }
}

class KiwaSyncApplication : Application() {
    lateinit var container: KiwaSyncContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = KiwaSyncContainer(this)
        com.example.worker.CacheCleanupWorker.schedulePeriodic(this)
    }
}
