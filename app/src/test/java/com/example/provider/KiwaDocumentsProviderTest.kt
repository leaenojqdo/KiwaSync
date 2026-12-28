package com.example.provider

import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.security.EncryptedEnvelope
import com.example.core.security.VaultCipher
import com.example.core.serve.ActiveRcloneServeSummary
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.LocalServerManager
import com.example.core.serve.LocalServerRepository
import com.example.core.serve.NetworkInterfaceInfo
import com.example.core.serve.RcloneServeEngine
import com.example.core.serve.ServeTargetBuilder
import com.example.core.serve.ServerCredentialStore
import com.example.core.serve.ServerProtocol
import com.example.core.serve.StartedServeHandle
import com.example.data.db.KiwaDatabase
import com.example.engine.EngineStatus
import com.sun.net.httpserver.HttpServer
import java.io.FileNotFoundException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KiwaDocumentsProviderTest {

    private lateinit var context: Context
    private lateinit var db: KiwaDatabase
    private lateinit var repository: LocalServerRepository
    private lateinit var manager: LocalServerManager
    private lateinit var backend: KiwaSafBackend
    private lateinit var provider: KiwaDocumentsProvider
    private lateinit var httpServer: HttpServer
    private var port: Int = 0
    private val fakeEngine = FakeServeEngine()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, KiwaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = LocalServerRepository(
            dao = db.localServerDao(),
            credentialStore = ServerCredentialStore(InMemoryAesVaultCipher()),
        )
        manager = LocalServerManager(
            repository = repository,
            serveEngine = fakeEngine,
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", hasEnvShim = true, configPath = "/tmp/rclone.conf") },
            listConfiguredRemotes = { Result.success(setOf("gdrive", "crypt_movies")) },
            lanAddressesProvider = { listOf("192.168.1.50") },
            socketBindableCheck = { _, _ -> true },
            logger = { _, _ -> },
            activeWifiInterfaceProvider = {
                NetworkInterfaceInfo("wlan0", "192.168.1.50", true, true, true)
            },
            onActiveServersChanged = {
                KiwaDocumentsProvider.notifyRootsChanged(context)
            },
        )
        backend = KiwaSafBackend(
            serverRepository = repository,
            serverManager = manager,
        )

        val authority = KiwaDocumentsProvider.authority(context)
        val info = ProviderInfo().apply {
            this.authority = authority
            this.exported = true
            this.grantUriPermissions = true
            this.readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            this.writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        provider = KiwaDocumentsProvider()
        provider.attachInfo(context, info)
        provider.backendOverrideForTest = backend

        httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 16)
        port = httpServer.address.port
        httpServer.executor = Executors.newCachedThreadPool()
        httpServer.createContext("/") { ex ->
            val path = SafHttpRangeClient.percentDecodePath(ex.requestURI.rawPath)
            when {
                ex.requestMethod.equals("PROPFIND", ignoreCase = true) -> {
                    val xml = """
                        <?xml version="1.0" encoding="utf-8"?>
                        <D:multistatus xmlns:D="DAV:">
                          <D:response>
                            <D:href>/</D:href>
                            <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
                          </D:response>
                          <D:response>
                            <D:href>/Series%20espa%C3%B1ol/</D:href>
                            <D:propstat><D:prop>
                              <D:displayname>Series español</D:displayname>
                              <D:resourcetype><D:collection/></D:resourcetype>
                            </D:prop></D:propstat>
                          </D:response>
                          <D:response>
                            <D:href>/nota.txt</D:href>
                            <D:propstat><D:prop>
                              <D:displayname>nota.txt</D:displayname>
                              <D:resourcetype/>
                              <D:getcontentlength>12</D:getcontentlength>
                              <D:getcontenttype>text/plain</D:getcontenttype>
                            </D:prop></D:propstat>
                          </D:response>
                        </D:multistatus>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.set("Content-Type", "application/xml")
                    ex.sendResponseHeaders(207, xml.size.toLong())
                    ex.responseBody.use { it.write(xml) }
                }
                path == "/nota.txt" -> {
                    val body = "Hola KiwaSAF".toByteArray(StandardCharsets.UTF_8)
                    if (ex.requestMethod == "HEAD") {
                        ex.responseHeaders.set("Content-Length", body.size.toString())
                        ex.responseHeaders.set("Content-Type", "text/plain")
                        ex.sendResponseHeaders(200, -1)
                    } else {
                        ex.responseHeaders.set("Content-Range", "bytes 0-11/12")
                        ex.sendResponseHeaders(206, body.size.toLong())
                        ex.responseBody.use { it.write(body) }
                    }
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
            ex.close()
        }
        httpServer.start()
    }

    @After
    fun tearDown() {
        provider.shutdown()
        httpServer.stop(0)
        db.close()
    }

    @Test
    fun manifestRegistration_hasManageDocumentsExportedAndDocumentsAction() {
        val authority = KiwaDocumentsProvider.authority(context)
        val pm = context.packageManager
        val info = pm.resolveContentProvider(authority, 0)
        assertNotNull("KiwaDocumentsProvider must be registered in AndroidManifest.xml", info)
        info!!
        assertTrue(info.exported)
        assertTrue(info.grantUriPermissions)
        assertEquals(android.Manifest.permission.MANAGE_DOCUMENTS, info.readPermission)
        assertEquals(android.Manifest.permission.MANAGE_DOCUMENTS, info.writePermission)
    }

    @Test
    fun queryRoots_publishesOnlyActiveHttpAndWebdav_excludesDlnaAndStopped_andNotifies() = runTest {
        val webdavId = repository.saveServer(
            LocalServerConfig(name = "Mi almacenamiento", protocol = ServerProtocol.WEBDAV, remoteName = "gdrive", listenAddress = "127.0.0.1", port = port),
        ).getOrThrow()
        val httpId = repository.saveServer(
            LocalServerConfig(name = "Películas", protocol = ServerProtocol.HTTP, remoteName = "crypt_movies", listenAddress = "127.0.0.1", port = port + 1),
        ).getOrThrow()
        val dlnaId = repository.saveServer(
            LocalServerConfig(name = "TV Sala", protocol = ServerProtocol.DLNA, remoteName = "gdrive", listenAddress = "192.168.1.50", port = 7879),
        ).getOrThrow()

        // All stopped -> 0 roots
        assertEquals(0, readRootRows().size)

        val shadowResolver = shadowOf(context.contentResolver)
        val rootsUri = DocumentsContract.buildRootsUri(KiwaDocumentsProvider.authority(context))

        // Start WebDAV and DLNA -> only WebDAV appears!
        manager.startServer(webdavId).getOrThrow()
        manager.startServer(dlnaId).getOrThrow()
        val afterWebdav = readRootRows()
        assertEquals(1, afterWebdav.size)
        assertEquals("WebDAV — Mi almacenamiento", afterWebdav[0]["title"])
        val originalRootId = afterWebdav[0]["root_id"]!!
        val originalDocId = afterWebdav[0]["document_id"]!!
        assertTrue(shadowResolver.notifiedUris.any { it.uri == rootsUri })

        // Start HTTP -> both WebDAV and HTTP appear (DLNA still excluded)
        manager.startServer(httpId).getOrThrow()
        val both = readRootRows()
        assertEquals(2, both.size)
        assertTrue(both.any { it["title"] == "HTTP — Películas" })

        // Stop WebDAV -> disappears; restart -> exact same rootId & documentId restored!
        manager.stopServer(webdavId).getOrThrow()
        assertEquals(1, readRootRows().size)
        try {
            provider.queryDocument(originalDocId, null)
            fail("Stopped server must fail clearly on queryDocument")
        } catch (e: FileNotFoundException) {
            assertTrue(e.message.orEmpty().contains("detenido"))
        }

        manager.startServer(webdavId).getOrThrow()
        val restarted = readRootRows().first { it["title"] == "WebDAV — Mi almacenamiento" }
        assertEquals(originalRootId, restarted["root_id"])
        assertEquals(originalDocId, restarted["document_id"])

        // Permanent deletion -> clear error, no ID reuse
        manager.stopServer(webdavId).getOrThrow()
        repository.deleteServer(webdavId)
        try {
            provider.queryDocument(originalDocId, null)
            fail("Deleted server must throw FileNotFoundException")
        } catch (e: FileNotFoundException) {
            assertTrue(e.message.orEmpty().contains("eliminado"))
        }
    }

    @Test
    fun queryDocumentChildrenTypeAndIsChild_supportSubsetProjectionsAndUnicode() = runTest {
        val webdavId = repository.saveServer(
            LocalServerConfig(name = "Mi almacenamiento", protocol = ServerProtocol.WEBDAV, remoteName = "gdrive", listenAddress = "127.0.0.1", port = port),
        ).getOrThrow()
        manager.startServer(webdavId).getOrThrow()

        val root = readRootRows().single()
        val rootDocId = root["document_id"]!!

        // Subset projection queryDocument must not throw
        provider.queryDocument(rootDocId, arrayOf(Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("WebDAV — Mi almacenamiento", c.getString(0))
            assertEquals(SafHttpRangeClient.MIME_TYPE_DIR, c.getString(1))
        }

        // queryChildDocuments returns Unicode folder + file
        val childIds = mutableMapOf<String, String>()
        provider.queryChildDocuments(rootDocId, null, null as String?).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(c.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME))
                val id = c.getString(c.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID))
                childIds[name] = id
            }
        }
        assertTrue(childIds.containsKey("Series español"))
        assertTrue(childIds.containsKey("nota.txt"))

        val folderDocId = childIds["Series español"]!!
        val noteDocId = childIds["nota.txt"]!!

        assertEquals(SafHttpRangeClient.MIME_TYPE_DIR, provider.getDocumentType(folderDocId))
        assertEquals("text/plain", provider.getDocumentType(noteDocId))

        // isChildDocument for ACTION_OPEN_DOCUMENT_TREE
        assertTrue(provider.isChildDocument(rootDocId, folderDocId))
        assertTrue(provider.isChildDocument(rootDocId, noteDocId))
        assertFalse(provider.isChildDocument(folderDocId, noteDocId))
    }

    @Test
    fun openDocument_rejectsWriteModes() = runTest {
        val webdavId = repository.saveServer(
            LocalServerConfig(name = "Mi almacenamiento", protocol = ServerProtocol.WEBDAV, remoteName = "gdrive", listenAddress = "127.0.0.1", port = port),
        ).getOrThrow()
        manager.startServer(webdavId).getOrThrow()
        val rootDocId = readRootRows().single()["document_id"]!!
        val key = SafDocumentId.decode(rootDocId).serverKey
        val noteDocId = SafDocumentId.encode(key, "nota.txt")

        for (badMode in listOf("w", "rw", "wt", "rwt")) {
            try {
                provider.openDocument(noteDocId, badMode, null)
                fail("Expected UnsupportedOperationException for mode=$badMode")
            } catch (_: UnsupportedOperationException) {
                // expected
            }
        }

        // openProxyCallback directly confirms real metadata & Range read works end-to-end
        val cb = backend.openProxyCallback(noteDocId)
        assertEquals(12L, cb.onGetSize())
        val buf = ByteArray(12)
        assertEquals(12, cb.onRead(0L, 12, buf))
        assertEquals("Hola KiwaSAF", String(buf, StandardCharsets.UTF_8))
        cb.onRelease()
    }

    private fun readRootRows(): List<Map<String, String?>> {
        val rows = mutableListOf<Map<String, String?>>()
        val cursor: Cursor = provider.queryRoots(null)
        cursor.use { c ->
            while (c.moveToNext()) {
                rows += mapOf(
                    "root_id" to c.getString(c.getColumnIndexOrThrow(Root.COLUMN_ROOT_ID)),
                    "title" to c.getString(c.getColumnIndexOrThrow(Root.COLUMN_TITLE)),
                    "document_id" to c.getString(c.getColumnIndexOrThrow(Root.COLUMN_DOCUMENT_ID)),
                )
            }
        }
        return rows
    }

    private class FakeServeEngine : RcloneServeEngine {
        private var seq = 0
        private val active = linkedMapOf<String, ActiveRcloneServeSummary>()
        override suspend fun listSupportedTypes(): Result<Set<String>> = Result.success(setOf("http", "webdav", "dlna"))

        override suspend fun startServer(config: LocalServerConfig, passwordChars: CharArray?): Result<StartedServeHandle> {
            val params = ServeTargetBuilder.buildServeStartParams(config, passwordChars).getOrThrow()
            passwordChars?.fill('\u0000')
            val id = "${config.protocol.rcloneType}-${++seq}"
            val addr = params.getString("addr")
            active[id] = ActiveRcloneServeSummary(id, config.protocol.rcloneType, addr, params.getString("fs"))
            return Result.success(StartedServeHandle(id, addr))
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
        private val key = SecretKeySpec(ByteArray(32) { (it + 11).toByte() }, "AES")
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
