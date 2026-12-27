package com.example.core.serve

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.security.EncryptedEnvelope
import com.example.core.security.VaultCipher
import com.example.data.db.KiwaDatabase
import com.example.engine.EngineStatus
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalServerManagerTest {

    private lateinit var db: KiwaDatabase
    private lateinit var repository: LocalServerRepository
    private lateinit var fakeServeEngine: FakeRcloneServeEngine
    private val activeNotifications = mutableListOf<List<ActiveServerNotificationSummary>>()
    private val logs = mutableListOf<Pair<String, String>>()
    private var configuredRemotes = setOf("gdrive", "crypt_movies")

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, KiwaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = LocalServerRepository(
            dao = db.localServerDao(),
            credentialStore = ServerCredentialStore(InMemoryAesVaultCipher()),
        )
        fakeServeEngine = FakeRcloneServeEngine()
        activeNotifications.clear()
        logs.clear()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun createManager(
        engineStatus: EngineStatus = EngineStatus.Ready("v1.76.1", hasEnvShim = true, configPath = "/tmp/rclone.conf"),
        socketBindable: (String, Int) -> Boolean = { _, _ -> true },
        activeWifiInterface: NetworkInterfaceInfo? = NetworkInterfaceInfo(
            name = "wlan0",
            ipv4Address = "192.168.1.50",
            supportsMulticast = true,
            isPrivateLan = true,
            isWifiLike = true,
        ),
    ): LocalServerManager = LocalServerManager(
        repository = repository,
        serveEngine = fakeServeEngine,
        ensureEngineReady = { engineStatus },
        listConfiguredRemotes = { Result.success(configuredRemotes) },
        lanAddressesProvider = { listOf("192.168.1.50") },
        socketBindableCheck = socketBindable,
        logger = { lvl, msg -> logs += lvl to msg },
        onActiveServersChanged = { activeNotifications += it },
        activeWifiInterfaceProvider = { activeWifiInterface },
    )

    @Test
    fun repository_sealsPasswordAndNeverStoresPlaintextInDatabase() = runTest {
        val secret = "SuperSecret!987"
        val id = repository.saveServer(
            LocalServerConfig(
                name = "Kodi",
                protocol = ServerProtocol.WEBDAV,
                remoteName = "crypt_movies",
                authEnabled = true,
                authUsername = "kodi",
            ),
            newPassword = secret.toCharArray(),
        ).getOrThrow()

        val raw = db.localServerDao().findWithSourcesById(id)!!.server
        val blob = raw.authPasswordEnc!!
        assertFalse(String(blob, Charsets.UTF_8).contains(secret))

        val unsealed = repository.unsealPassword(id).getOrThrow()!!
        assertEquals(secret, String(unsealed))
        unsealed.fill('\u0000')
    }

    @Test
    fun manager_runsMultipleIndependentServers_preventsDuplicatesAndStopsCleanly() = runTest {
        val manager = createManager()
        val idWebdav = repository.saveServer(
            LocalServerConfig(
                name = "Cine WebDAV",
                protocol = ServerProtocol.WEBDAV,
                remoteName = "crypt_movies",
                listenAddress = "127.0.0.1",
                port = 8080,
                authEnabled = true,
                authUsername = "kodi",
            ),
            newPassword = "kodi-password".toCharArray(),
        ).getOrThrow()

        val idHttp = repository.saveServer(
            LocalServerConfig(
                name = "Docs HTTP",
                protocol = ServerProtocol.HTTP,
                remoteName = "gdrive",
                listenAddress = "0.0.0.0",
                port = 8081,
                readOnly = true,
            ),
        ).getOrThrow()

        val firstStart = manager.startServer(idWebdav).getOrThrow()
        assertEquals(LocalServerState.RUNNING, firstStart.state)
        assertEquals(1, fakeServeEngine.startCalls)
        assertEquals(listOf("http://kodi@127.0.0.1:8080/"), firstStart.accessUrls)
        // Confirm password is never written to logs
        assertTrue(logs.none { it.second.contains("kodi-password") })

        // Duplicate start call must be idempotent
        val dupStart = manager.startServer(idWebdav).getOrThrow()
        assertEquals(firstStart.rcloneServeId, dupStart.rcloneServeId)
        assertEquals(1, fakeServeEngine.startCalls)

        // Start second independent server
        val secondStart = manager.startServer(idHttp).getOrThrow()
        assertEquals(LocalServerState.RUNNING, secondStart.state)
        assertEquals(2, fakeServeEngine.startCalls)
        assertEquals(2, activeNotifications.last().size)

        // Stop only the first server; second stays alive
        manager.stopServer(idWebdav).getOrThrow()
        assertEquals(LocalServerState.STOPPED, manager.runtimeStates.value[idWebdav]?.state)
        assertEquals(LocalServerState.RUNNING, manager.runtimeStates.value[idHttp]?.state)
        assertEquals(1, activeNotifications.last().size)

        // Stop all clears remaining server and notifies foreground service to stop
        manager.stopAllServers().getOrThrow()
        assertEquals(LocalServerState.STOPPED, manager.runtimeStates.value[idHttp]?.state)
        assertEquals(0, activeNotifications.last().size)
    }

    @Test
    fun manager_rejectsPortConflictsAndMissingServeSupport() = runTest {
        val manager = createManager()
        val id1 = repository.saveServer(
            LocalServerConfig(name = "S1", protocol = ServerProtocol.WEBDAV, remoteName = "gdrive", port = 8090),
        ).getOrThrow()
        val id2 = repository.saveServer(
            LocalServerConfig(name = "S2", protocol = ServerProtocol.HTTP, remoteName = "gdrive", listenAddress = "0.0.0.0", port = 8090),
        ).getOrThrow()

        assertTrue(manager.startServer(id1).isSuccess)
        val conflict = manager.startServer(id2)
        assertTrue(conflict.isFailure)
        assertEquals(LocalServerState.ERROR, manager.runtimeStates.value[id2]?.state)

        // Simulate older librclone.aar without serve/* endpoints
        fakeServeEngine.supportedTypesResult = Result.failure(IllegalStateException("serve/types no disponible"))
        val missingSupport = manager.refreshCapabilities()
        assertTrue(missingSupport.isFailure)
        assertTrue(manager.serveCapabilityError.value!!.contains("serve/types"))

        // Simulate OS socket already occupied
        fakeServeEngine.supportedTypesResult = Result.success(setOf("http", "webdav"))
        val busySocketMgr = createManager(socketBindable = { _, _ -> false })
        val busyRes = busySocketMgr.startServer(id1)
        assertTrue(busyRes.isFailure)
        assertTrue(busyRes.exceptionOrNull()!!.message!!.contains("8090"))
    }

    @Test
    fun manager_reconcilesDeletedRemoteAfterConfigImport() = runTest {
        val manager = createManager()
        val id = repository.saveServer(
            LocalServerConfig(name = "Movies", protocol = ServerProtocol.WEBDAV, remoteName = "crypt_movies", port = 8095),
        ).getOrThrow()

        assertTrue(manager.startServer(id).isSuccess)
        configuredRemotes = setOf("gdrive") // crypt_movies removed after import
        manager.reconcileAfterConfigChange()

        val state = manager.runtimeStates.value[id]!!
        assertEquals(LocalServerState.ERROR, state.state)
        assertTrue(state.errorMessage!!.contains("crypt_movies"))
        assertNull(state.rcloneServeId)
    }

    @Test
    fun manager_supportsSimultaneousDlnaWebdavHttp_andPreservesStableUuid() = runTest {
        val manager = createManager()
        val dlnaId = repository.saveServer(
            LocalServerConfig(
                name = "TV",
                protocol = ServerProtocol.DLNA,
                targetMode = ServeTargetMode.GROUPING_UNION,
                sources = listOf(
                    ServerSource(mountName = "a", remoteName = "gdrive", remotePath = "Videos"),
                    ServerSource(mountName = "b", remoteName = "crypt_movies", remotePath = ""),
                ),
                listenAddress = "192.168.1.50",
                port = 7879,
                dlnaFriendlyName = "Kiwa TV",
                dlnaInterfaceName = "wlan0",
                dlnaAnnounceIntervalSec = 180,
            ),
        ).getOrThrow()

        val savedFirst = repository.findServer(dlnaId)!!
        assertTrue(savedFirst.dlnaUuid.isNotBlank())

        // Editing / renaming server MUST preserve the original stable UUID
        repository.saveServer(
            savedFirst.copy(name = "TV Dormitorio", dlnaFriendlyName = "Kiwa Dormitorio"),
        ).getOrThrow()
        val savedRenamed = repository.findServer(dlnaId)!!
        assertEquals(savedFirst.dlnaUuid, savedRenamed.dlnaUuid)

        val webdavId = repository.saveServer(
            LocalServerConfig(
                name = "Kodi WebDAV",
                protocol = ServerProtocol.WEBDAV,
                remoteName = "crypt_movies",
                port = 8080,
            ),
        ).getOrThrow()

        assertTrue(manager.startServer(dlnaId).isSuccess)
        assertEquals("192.168.1.50", fakeServeEngine.lastStartedConfig?.listenAddress)
        assertEquals("wlan0", fakeServeEngine.lastStartedConfig?.dlnaInterfaceName)
        assertTrue(manager.startServer(webdavId).isSuccess)
        assertEquals(2, activeNotifications.last().size)
        assertEquals(1, activeNotifications.last().count { it.protocol == ServerProtocol.DLNA })

        // Missing "dlna" in serve/types fails honestly
        fakeServeEngine.supportedTypesResult = Result.success(setOf("http", "webdav"))
        manager.stopServer(dlnaId).getOrThrow()
        val missingRes = manager.startServer(dlnaId)
        assertTrue(missingRes.isFailure)
        assertTrue(missingRes.exceptionOrNull()!!.message!!.contains("dlna"))
    }


    @Test
    fun manager_refusesDlnaWithoutActiveWifi_andNeverCallsRclone() = runTest {
        val manager = createManager(activeWifiInterface = null)
        val dlnaId = repository.saveServer(
            LocalServerConfig(
                name = "DLNA sin Wi-Fi",
                protocol = ServerProtocol.DLNA,
                targetMode = ServeTargetMode.SINGLE_REMOTE,
                remoteName = "gdrive",
                listenAddress = "0.0.0.0",
                port = 7879,
            ),
        ).getOrThrow()

        val result = manager.startServer(dlnaId)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("Wi-Fi activa"))
        assertEquals(0, fakeServeEngine.startCalls)
        assertEquals(LocalServerState.ERROR, manager.runtimeStates.value[dlnaId]?.state)
    }

    private class FakeRcloneServeEngine : RcloneServeEngine {
        var supportedTypesResult: Result<Set<String>> = Result.success(setOf("http", "webdav", "dlna"))
        var startCalls = 0
        var lastStartedConfig: LocalServerConfig? = null
        private val active = linkedMapOf<String, ActiveRcloneServeSummary>()

        override suspend fun listSupportedTypes(): Result<Set<String>> = supportedTypesResult

        override suspend fun startServer(
            config: LocalServerConfig,
            passwordChars: CharArray?,
        ): Result<StartedServeHandle> {
            return try {
                val params = ServeTargetBuilder.buildServeStartParams(config, passwordChars).getOrThrow()
                lastStartedConfig = config
                startCalls++
                val id = "${config.protocol.rcloneType}-$startCalls"
                val addr = params.getString("addr")
                active[id] = ActiveRcloneServeSummary(
                    id = id,
                    type = config.protocol.rcloneType,
                    addr = addr,
                    fsTarget = params.getString("fs"),
                )
                Result.success(StartedServeHandle(id = id, addr = addr))
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                passwordChars?.fill('\u0000')
            }
        }

        override suspend fun stopServer(serveId: String): Result<Unit> {
            active.remove(serveId)
            return Result.success(Unit)
        }

        override suspend fun stopAllServers(): Result<Unit> {
            active.clear()
            return Result.success(Unit)
        }

        override suspend fun listActiveServers(): Result<List<ActiveRcloneServeSummary>> =
            Result.success(active.values.toList())
    }

    private class InMemoryAesVaultCipher : VaultCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        override val providerName: String = "TestAES"
        override fun isHardwareBackedAvailable(): Boolean = false

        override fun encrypt(plaintext: ByteArray): EncryptedEnvelope {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return EncryptedEnvelope(iv = cipher.iv.copyOf(), ciphertext = cipher.doFinal(plaintext))
        }

        override fun decrypt(envelope: EncryptedEnvelope): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, envelope.iv))
            return cipher.doFinal(envelope.ciphertext)
        }
    }
}
