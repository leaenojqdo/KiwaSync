package com.example.provider

import android.content.Context
import android.system.ErrnoException
import android.system.OsConstants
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
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Targeted diagnostic & comparative test suite reproducing the Moto E32 / Android 11
 * Just Player SAF playback workload against a sparse 32 MiB virtual movie served over
 * real loopback TCP with simulated cloud open latency (never stores or downloads 32 MiB!).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SafStreamingAndComparativeTest {

    private val virtualMovieSize = 32L * 1024L * 1024L // 32 MiB deterministic sparse content
    private lateinit var server: HttpServer
    private var port: Int = 0
    private val httpGetCount = AtomicInteger(0)
    private val headCount = AtomicInteger(0)
    private val propfindCount = AtomicInteger(0)
    private val lastAcceptEncoding = CopyOnWriteArrayList<String>()
    private val lastRangeHeaders = CopyOnWriteArrayList<String>()
    private var simulatedCloudOpenDelayMs: Long = 0L
    private var omitHeadContentLength: Boolean = false
    private var forceGzipEncoding: Boolean = false
    private var slowStatLatch: CountDownLatch? = null
    private var listShouldFailOnce: Boolean = false
    private var listCalls = AtomicInteger(0)

    private val diagEvents = CopyOnWriteArrayList<SafDiagnosticEvent>()
    private lateinit var okHttp: OkHttpClient
    private lateinit var rangeClient: SafHttpRangeClient

    @Before
    fun setUp() {
        httpGetCount.set(0)
        headCount.set(0)
        propfindCount.set(0)
        listCalls.set(0)
        lastAcceptEncoding.clear()
        lastRangeHeaders.clear()
        diagEvents.clear()
        simulatedCloudOpenDelayMs = 0L
        omitHeadContentLength = false
        forceGzipEncoding = false
        slowStatLatch = null
        listShouldFailOnce = false

        okHttp = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
        rangeClient = SafHttpRangeClient(
            client = okHttp,
            diagnostics = { diagEvents.add(it) },
        )

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 32)
        port = server.address.port
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    @After
    fun tearDown() {
        slowStatLatch?.countDown()
        server.stop(0)
    }

    private fun expectedByte(offset: Long): Byte =
        ((offset * 131L + (offset ushr 7) * 17L + 43L) and 0xFFL).toByte()

    private fun expectedSlice(offset: Long, length: Int): ByteArray =
        ByteArray(length) { idx -> expectedByte(offset + idx.toLong()) }

    private fun endpoint(protocol: ServerProtocol): SafServerEndpoint {
        val cfg = LocalServerConfig(
            id = 1L,
            name = "Cine",
            protocol = protocol,
            remoteName = "gdrive",
            listenAddress = "127.0.0.1",
            port = port,
        )
        return SafHttpRangeClient.resolveLoopbackEndpoint(cfg, "127.0.0.1:$port", null)
    }

    private fun handle(ex: HttpExchange) {
        try {
            val method = ex.requestMethod.uppercase()
            val path = SafHttpRangeClient.percentDecodePath(ex.requestURI.rawPath)
            if (method == "HEAD") {
                headCount.incrementAndGet()
                slowStatLatch?.await(5, TimeUnit.SECONDS)
                if (path == "/movie.mkv") {
                    ex.responseHeaders.set("Content-Type", "video/x-matroska")
                    ex.responseHeaders.set("Accept-Ranges", "bytes")
                    if (!omitHeadContentLength) {
                        ex.responseHeaders.set("Content-Length", virtualMovieSize.toString())
                    }
                    ex.sendResponseHeaders(200, -1)
                } else {
                    ex.sendResponseHeaders(404, -1)
                }
                return
            }

            if (method == "PROPFIND") {
                propfindCount.incrementAndGet()
                slowStatLatch?.await(5, TimeUnit.SECONDS)
                val xml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:">
                      <D:response>
                        <D:href>/movie.mkv</D:href>
                        <D:propstat><D:prop>
                          <D:displayname>movie.mkv</D:displayname>
                          <D:resourcetype/>
                          <D:getcontentlength>$virtualMovieSize</D:getcontentlength>
                          <D:getcontenttype>video/x-matroska</D:getcontenttype>
                        </D:prop></D:propstat>
                      </D:response>
                    </D:multistatus>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "application/xml")
                ex.sendResponseHeaders(207, xml.size.toLong())
                ex.responseBody.use { it.write(xml) }
                return
            }

            if (method == "GET" && path == "/") {
                val n = listCalls.incrementAndGet()
                if (listShouldFailOnce && n == 1) {
                    ex.sendResponseHeaders(503, -1)
                    return
                }
                val html = """
                    <html><body>
                    <a href="movie.mkv" data-bytes="$virtualMovieSize">movie.mkv</a>
                    </body></html>
                """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                ex.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                ex.sendResponseHeaders(200, html.size.toLong())
                ex.responseBody.use { it.write(html) }
                return
            }

            if (method == "GET" && path == "/movie.mkv") {
                httpGetCount.incrementAndGet()
                ex.requestHeaders.getFirst("Accept-Encoding")?.let { lastAcceptEncoding.add(it) }
                val range = ex.requestHeaders.getFirst("Range").orEmpty()
                lastRangeHeaders.add(range)

                if (simulatedCloudOpenDelayMs > 0L) {
                    Thread.sleep(simulatedCloudOpenDelayMs)
                }

                if (forceGzipEncoding) {
                    ex.responseHeaders.set("Content-Encoding", "gzip")
                }

                val spec = range.removePrefix("bytes=").split('-')
                val start = spec[0].toLong()
                val end = spec.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toLong() ?: (virtualMovieSize - 1L)
                if (start >= virtualMovieSize) {
                    ex.responseHeaders.set("Content-Range", "bytes */$virtualMovieSize")
                    ex.sendResponseHeaders(416, -1)
                    return
                }
                val safeEnd = minOf(end, virtualMovieSize - 1L)
                val len = safeEnd - start + 1L
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("Content-Range", "bytes $start-$safeEnd/$virtualMovieSize")
                ex.responseHeaders.set("Content-Type", "video/x-matroska")
                ex.sendResponseHeaders(206, len)

                val chunk = ByteArray(16 * 1024)
                var pos = start
                var remaining = len
                ex.responseBody.use { out ->
                    while (remaining > 0L) {
                        val step = minOf(remaining, chunk.size.toLong()).toInt()
                        for (i in 0 until step) chunk[i] = expectedByte(pos + i.toLong())
                        out.write(chunk, 0, step)
                        out.flush()
                        pos += step.toLong()
                        remaining -= step.toLong()
                    }
                }
                return
            }

            ex.sendResponseHeaders(404, -1)
        } catch (_: IOException) {
            // Expected when streaming client cancels mid-stream on seek/release
        } catch (_: InterruptedException) {
            // Expected on teardown
        } finally {
            ex.close()
        }
    }

    @Test
    fun comparativeBenchmark_directWebDav_vs_legacyClosedRanges_vs_newStreamingSaf() {
        simulatedCloudOpenDelayMs = 20L // Realistic local+cloud open TTFB per HTTP GET
        val seqChunks = 16
        val chunkSize = 128 * 1024 // 128 KiB typical Android 11 FUSE read size

        // 1. Direct WebDAV baseline (1 open-ended GET Range: bytes=0- streaming 2 MiB)
        httpGetCount.set(0)
        val tDirectStart = System.nanoTime()
        val directReq = Request.Builder()
            .url("http://127.0.0.1:$port/movie.mkv")
            .get()
            .header("Accept-Encoding", "identity")
            .header("Range", "bytes=0-")
            .build()
        val directRead = okHttp.newCall(directReq).let { call ->
            call.execute().use { resp ->
                assertEquals(206, resp.code)
                val buf = ByteArray(chunkSize)
                val stream = resp.body!!.byteStream()
                var total = 0L
                for (i in 0 until seqChunks) {
                    var got = 0
                    while (got < chunkSize) {
                        val r = stream.read(buf, got, chunkSize - got)
                        if (r <= 0) break
                        got += r
                    }
                    assertEquals(chunkSize, got)
                    total += got
                }
                call.cancel()
                total
            }
        }
        val directMs = (System.nanoTime() - tDirectStart) / 1_000_000L
        val directOpens = httpGetCount.get()
        assertEquals(1, directOpens)
        assertEquals((seqChunks * chunkSize).toLong(), directRead)

        // 2. Old SAF behavior (closed Range per onRead) — reproduces cloud-open thrashing
        httpGetCount.set(0)
        val tOldStart = System.nanoTime()
        val oldCb = RemoteRangeProxyCallback(
            endpoint = endpoint(ServerProtocol.WEBDAV),
            relativePath = "movie.mkv",
            rootDisplayName = "WebDAV — Cine",
            httpClient = rangeClient,
            initialKnownSize = virtualMovieSize,
            useOpenEndedStreaming = false,
            headCacheCapacity = 0,
            rollingCacheCapacity = 0,
        )
        val buf = ByteArray(chunkSize)
        for (i in 0 until seqChunks) {
            val offset = i.toLong() * chunkSize
            assertEquals(chunkSize, oldCb.onRead(offset, chunkSize, buf))
            assertArrayEquals(expectedSlice(offset, chunkSize), buf)
        }
        oldCb.onRelease()
        val oldMs = (System.nanoTime() - tOldStart) / 1_000_000L
        val oldOpens = httpGetCount.get()
        assertEquals(seqChunks, oldOpens) // 16 separate cloud opens!

        // 3. New SAF streaming cursor (both WebDAV and HTTP protocols)
        for (proto in listOf(ServerProtocol.WEBDAV, ServerProtocol.HTTP)) {
            httpGetCount.set(0)
            diagEvents.clear()
            val tNewStart = System.nanoTime()
            val newCb = RemoteRangeProxyCallback(
                endpoint = endpoint(proto),
                relativePath = "movie.mkv",
                rootDisplayName = "${proto.displayName} — Cine",
                httpClient = rangeClient,
                initialKnownSize = virtualMovieSize,
                useOpenEndedStreaming = true,
            )
            // Initial tiny 4 KB probe + sequential 128 KB chunks
            val probeBuf = ByteArray(4096)
            assertEquals(4096, newCb.onRead(0L, 4096, probeBuf))
            assertArrayEquals(expectedSlice(0L, 4096), probeBuf)

            for (i in 0 until seqChunks) {
                val offset = i.toLong() * chunkSize
                assertEquals(chunkSize, newCb.onRead(offset, chunkSize, buf))
                assertArrayEquals(expectedSlice(offset, chunkSize), buf)
            }
            newCb.onRelease()
            val newMs = (System.nanoTime() - tNewStart) / 1_000_000L
            val newOpens = httpGetCount.get()

            assertEquals("Expected 1 persistent stream for $proto (matching direct WebDAV)", 1, newOpens)
            assertTrue("Expected new SAF ($newMs ms) much faster than old SAF ($oldMs ms)", newMs < oldMs / 2)
            assertTrue("Expected stream reuse telemetry for $proto", newCb.streamReuses >= seqChunks - 1)
            assertTrue("Expected diagnostics latency recorded", diagEvents.any { it.latencyMs >= 0L })
            assertTrue("All requests must send Accept-Encoding: identity", lastAcceptEncoding.all { it == "identity" })
            println(
                "BENCHMARK[$proto]: direct=${directMs}ms(${directOpens} GET) " +
                    "oldSAF=${oldMs}ms(${oldOpens} GET) newSAF=${newMs}ms(${newOpens} GET, reuses=${newCb.streamReuses}, cacheHits=${newCb.cacheHits})",
            )
        }
    }

    @Test
    fun seekForwardBackward_headCache_rollingCache_forwardSkip_andEof() {
        val cb = RemoteRangeProxyCallback(
            endpoint = endpoint(ServerProtocol.WEBDAV),
            relativePath = "movie.mkv",
            rootDisplayName = "WebDAV — Cine",
            httpClient = rangeClient,
            initialKnownSize = virtualMovieSize,
            useOpenEndedStreaming = true,
        )

        // Initial 8 KB read at offset 0 (fills head cache + opens stream #1)
        val small = ByteArray(8 * 1024)
        assertEquals(small.size, cb.onRead(0L, small.size, small))
        assertArrayEquals(expectedSlice(0L, small.size), small)
        assertEquals(1, httpGetCount.get())

        // Small forward skip of 16 KB (<= 64 KB) reuses stream #1 WITHOUT opening a new HTTP GET
        val midAfterSkip = ByteArray(4096)
        val skipTarget = 24L * 1024L
        assertEquals(midAfterSkip.size, cb.onRead(skipTarget, midAfterSkip.size, midAfterSkip))
        assertArrayEquals(expectedSlice(skipTarget, midAfterSkip.size), midAfterSkip)
        assertEquals(1, httpGetCount.get())

        // Backward seek to offset 0 hits bounded HEAD cache with ZERO new HTTP GETs
        val backHead = ByteArray(4096)
        assertEquals(backHead.size, cb.onRead(0L, backHead.size, backHead))
        assertArrayEquals(expectedSlice(0L, backHead.size), backHead)
        assertEquals(1, httpGetCount.get())
        assertTrue(cb.cacheHits >= 1)

        // Far seek to end (simulating MKV Cues / MP4 moov at 32 MiB - 50 bytes) -> stream #2 + partial EOF
        val tailOffset = virtualMovieSize - 50L
        val tailBuf = ByteArray(200)
        assertEquals(50, cb.onRead(tailOffset, 200, tailBuf))
        assertArrayEquals(expectedSlice(tailOffset, 50), tailBuf.copyOfRange(0, 50))
        assertEquals(2, httpGetCount.get())

        // Backward seek right inside the 50-byte rolling tail hits RAM (no new HTTP GET)
        val tailSmall = ByteArray(20)
        assertEquals(20, cb.onRead(tailOffset + 10L, 20, tailSmall))
        assertArrayEquals(expectedSlice(tailOffset + 10L, 20), tailSmall)
        assertEquals(2, httpGetCount.get())

        // Read strictly at EOF returns 0
        assertEquals(0, cb.onRead(virtualMovieSize, 64, tailBuf))
        assertEquals(0, cb.onRead(virtualMovieSize + 1024L, 64, tailBuf))

        // Arbitrary mid-file seek (16 MiB + 1234 bytes) -> stream #3
        val arbOffset = 16L * 1024L * 1024L + 1234L
        val arbBuf = ByteArray(16 * 1024)
        assertEquals(arbBuf.size, cb.onRead(arbOffset, arbBuf.size, arbBuf))
        assertArrayEquals(expectedSlice(arbOffset, arbBuf.size), arbBuf)
        assertEquals(3, httpGetCount.get())

        cb.onRelease()
        assertEquals(0, cb.activeCallCount)
    }

    @Test
    fun onGetSize_fallsBackToRange00WhenHeadOmitsContentLength_andIsCancelable() {
        omitHeadContentLength = true
        val cb = RemoteRangeProxyCallback(
            endpoint = endpoint(ServerProtocol.HTTP),
            relativePath = "movie.mkv",
            rootDisplayName = "HTTP — Cine",
            httpClient = rangeClient,
            initialKnownSize = -1L,
        )
        assertEquals(virtualMovieSize, cb.onGetSize())
        cb.onRelease()

        // Cancelable slow onGetSize()
        slowStatLatch = CountDownLatch(1)
        val slowCb = RemoteRangeProxyCallback(
            endpoint = endpoint(ServerProtocol.HTTP),
            relativePath = "movie.mkv",
            rootDisplayName = "HTTP — Cine",
            httpClient = rangeClient,
            initialKnownSize = -1L,
        )
        val pool = Executors.newSingleThreadExecutor()
        val future = pool.submit<Long> { slowCb.onGetSize() }
        Thread.sleep(150)
        slowCb.onRelease()
        try {
            future.get(3, TimeUnit.SECONDS)
            fail("Expected cancellation ErrnoException from onGetSize()")
        } catch (e: Exception) {
            assertTrue("Expected ErrnoException, got ${e.cause}", e.cause is ErrnoException)
            val errno = (e.cause as ErrnoException).errno
            assertTrue(errno == OsConstants.ECANCELED || errno == OsConstants.EIO)
        } finally {
            slowStatLatch?.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun compressedGzipResponse_isRejectedForRangeIntegrity() {
        forceGzipEncoding = true
        val cb = RemoteRangeProxyCallback(
            endpoint = endpoint(ServerProtocol.HTTP),
            relativePath = "movie.mkv",
            rootDisplayName = "HTTP — Cine",
            httpClient = rangeClient,
            initialKnownSize = virtualMovieSize,
        )
        try {
            cb.onRead(0L, 128, ByteArray(128))
            fail("Expected ENOTSUP when server sends Content-Encoding: gzip")
        } catch (e: ErrnoException) {
            assertEquals(OsConstants.ENOTSUP, e.errno)
        } finally {
            cb.onRelease()
        }
    }

    @Test
    fun safBackend_cachesOnlyPositiveFileMetadata_reusesOnOpen_andNeverCachesFailures() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(ctx, KiwaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = LocalServerRepository(db.localServerDao(), ServerCredentialStore(TestAesCipher()))
            val mgr = LocalServerManager(
                repository = repo,
                serveEngine = DummyServeEngine(),
                ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/tmp/rclone.conf") },
                listConfiguredRemotes = { Result.success(setOf("gdrive")) },
                socketBindableCheck = { _, _ -> true },
                activeWifiInterfaceProvider = { NetworkInterfaceInfo("wlan0", "127.0.0.1", true, true, true) },
            )
            val nowMs = AtomicLong(1_000L)
            val backend = KiwaSafBackend(
                serverRepository = repo,
                serverManager = mgr,
                httpClient = rangeClient,
                clockMs = { nowMs.get() },
            )
            val srvId = repo.saveServer(
                LocalServerConfig(name = "Cine", protocol = ServerProtocol.HTTP, remoteName = "gdrive", listenAddress = "127.0.0.1", port = port),
            ).getOrThrow()
            mgr.startServer(srvId).getOrThrow()
            val rootDocId = backend.listActiveRoots().single().rootDocumentId
            val key = SafDocumentId.decode(rootDocId).serverKey
            val movieDocId = SafDocumentId.encode(key, "movie.mkv")

            // 1. Transient failure in directory listing is NEVER permanently cached
            listShouldFailOnce = true
            try {
                backend.queryChildDocuments(rootDocId)
                fail("Expected 503 error on first listing")
            } catch (_: SafProviderException) {
                // expected
            }
            val listed = backend.queryChildDocuments(rootDocId)
            assertEquals(1, listed.size)
            assertEquals(virtualMovieSize, listed[0].sizeBytes) // data-bytes parsed accurately!

            // 2. queryDocument + openProxyCallback hit positive cache -> 0 extra HEAD requests!
            val headsBefore = headCount.get()
            val meta = backend.queryDocument(movieDocId)
            assertEquals(virtualMovieSize, meta.sizeBytes)
            val cb = backend.openProxyCallback(movieDocId)
            assertEquals(virtualMovieSize, cb.onGetSize())
            cb.onRelease()
            assertEquals(headsBefore, headCount.get())

            // 3. After TTL expires (16 s), fresh HEAD is issued
            nowMs.addAndGet(16_000L)
            val metaAfterTtl = backend.queryDocument(movieDocId)
            assertEquals(virtualMovieSize, metaAfterTtl.sizeBytes)
            assertEquals(headsBefore + 1, headCount.get())

            // 4. Stopping server clears cached entries and fails clearly
            mgr.stopServer(srvId).getOrThrow()
            assertFalse(backend.listActiveRoots().isNotEmpty())
        } finally {
            db.close()
        }
    }

    private class DummyServeEngine : RcloneServeEngine {
        private var seq = 0
        private val active = linkedMapOf<String, ActiveRcloneServeSummary>()
        override suspend fun listSupportedTypes() = Result.success(setOf("http", "webdav"))
        override suspend fun startServer(config: LocalServerConfig, passwordChars: CharArray?): Result<StartedServeHandle> {
            val params = ServeTargetBuilder.buildServeStartParams(config, passwordChars).getOrThrow()
            val id = "srv-${++seq}"
            val addr = params.getString("addr")
            active[id] = ActiveRcloneServeSummary(id, config.protocol.rcloneType, addr, params.getString("fs"))
            return Result.success(StartedServeHandle(id, addr))
        }
        override suspend fun stopServer(serveId: String) = Result.success(Unit).also { active.remove(serveId) }
        override suspend fun stopAllServers() = Result.success(Unit).also { active.clear() }
        override suspend fun listActiveServers() = Result.success(active.values.toList())
    }

    private class TestAesCipher : VaultCipher {
        private val key = SecretKeySpec(ByteArray(32) { (it + 3).toByte() }, "AES")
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
