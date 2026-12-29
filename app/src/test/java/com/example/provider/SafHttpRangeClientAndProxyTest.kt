package com.example.provider

import android.system.ErrnoException
import android.system.OsConstants
import com.example.core.serve.LocalServerConfig
import com.example.core.serve.ServerProtocol
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SafHttpRangeClientAndProxyTest {

    private lateinit var server: HttpServer
    private var port: Int = 0
    private val client = SafHttpRangeClient(
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
    )

    private val payloadSize = 256 * 1024 // 256 KiB deterministic binary pattern
    private val payloadBytes = ByteArray(payloadSize) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
    private val totalBytesWrittenByServer = AtomicLong(0L)
    private val rangeRequestsSeen = AtomicInteger(0)
    private var requiredAuthHeader: String? = null
    private var ignoreRangeAndReturn200 = false
    private var sendBrokenContentRange = false
    private var slowStreamLatch: CountDownLatch? = null

    @Before
    fun setUp() {
        totalBytesWrittenByServer.set(0L)
        rangeRequestsSeen.set(0)
        requiredAuthHeader = null
        ignoreRangeAndReturn200 = false
        sendBrokenContentRange = false
        slowStreamLatch = null

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 32)
        port = server.address.port
        server.executor = Executors.newFixedThreadPool(8)
        server.createContext("/") { ex -> handleRequest(ex) }
        server.start()
    }

    @After
    fun tearDown() {
        slowStreamLatch?.countDown()
        server.stop(0)
    }

    private fun endpoint(protocol: ServerProtocol = ServerProtocol.HTTP, password: String? = null, user: String = "kiwa"): SafServerEndpoint {
        val cfg = LocalServerConfig(
            id = 1L,
            name = "Loopback",
            protocol = protocol,
            remoteName = "gdrive",
            listenAddress = "0.0.0.0",
            port = port,
            authEnabled = password != null,
            authUsername = if (password != null) user else "",
        )
        return SafHttpRangeClient.resolveLoopbackEndpoint(
            config = cfg,
            boundAddress = "0.0.0.0:$port",
            passwordChars = password?.toCharArray(),
        )
    }

    private fun handleRequest(ex: HttpExchange) {
        try {
            requiredAuthHeader?.let { expected ->
                val actual = ex.requestHeaders.getFirst("Authorization")
                if (actual != expected) {
                    ex.responseHeaders.set("WWW-Authenticate", "Basic realm=\"KiwaTest\"")
                    ex.sendResponseHeaders(401, -1)
                    return
                }
            }

            val rawPath = ex.requestURI.rawPath
            val decodedPath = SafHttpRangeClient.percentDecodePath(rawPath)
            val method = ex.requestMethod.uppercase()

            when {
                method == "PROPFIND" -> handlePropfind(ex, decodedPath)
                decodedPath == "/slow.bin" && method == "GET" -> {
                    slowStreamLatch?.await(5, TimeUnit.SECONDS)
                    val slice = payloadBytes.copyOfRange(0, 16)
                    ex.responseHeaders.set("Content-Range", "bytes 0-15/${payloadBytes.size}")
                    ex.sendResponseHeaders(206, slice.size.toLong())
                    ex.responseBody.use { it.write(slice) }
                }
                decodedPath == "/empty.txt" -> handleFile(ex, method, ByteArray(0), "text/plain")
                decodedPath == "/big.bin" ||
                    decodedPath == "/Carpeta con espacios/archivo ñ + 100%.bin" -> {
                    handleFile(ex, method, payloadBytes, "application/octet-stream")
                }
                decodedPath == "/" && method == "GET" -> {
                    val html = """
                        <!DOCTYPE html>
                        <html><body>
                        <a href="../">Parent Directory</a>
                        <a href="?sort=name">Sort</a>
                        <a href="https://example.com/evil">External</a>
                        <a href="Carpeta%20con%20espacios/">Carpeta con espacios/</a>
                        <a href="Notas%20C%2B%2B%20a%C3%B1o.txt">Notas C++ año.txt</a>
                        <a href="big.bin">big.bin</a>
                        </body></html>
                    """.trimIndent().toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
                    ex.sendResponseHeaders(200, html.size.toLong())
                    ex.responseBody.use { it.write(html) }
                }
                decodedPath == "/Carpeta con espacios" && method == "HEAD" -> {
                    ex.responseHeaders.set("Location", "/Carpeta%20con%20espacios/")
                    ex.sendResponseHeaders(301, -1)
                }
                else -> ex.sendResponseHeaders(404, -1)
            }
        } catch (_: IOException) {
            // Client disconnected or canceled in-flight call
        } finally {
            ex.close()
        }
    }

    private fun handlePropfind(ex: HttpExchange, decodedPath: String) {
        val xml = when (decodedPath.trimEnd('/')) {
            "" -> """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/</D:href>
                    <D:propstat><D:prop>
                      <D:resourcetype><D:collection/></D:resourcetype>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/Carpeta%20con%20espacios/</D:href>
                    <D:propstat><D:prop>
                      <D:displayname>Carpeta con espacios</D:displayname>
                      <D:resourcetype><D:collection/></D:resourcetype>
                      <D:getlastmodified>Tue, 01 Dec 2026 10:00:00 GMT</D:getlastmodified>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/big.bin</D:href>
                    <D:propstat><D:prop>
                      <D:displayname>big.bin</D:displayname>
                      <D:resourcetype/>
                      <D:getcontentlength>${payloadBytes.size}</D:getcontentlength>
                      <D:getcontenttype>application/octet-stream</D:getcontenttype>
                      <D:getlastmodified>Wed, 02 Dec 2026 12:30:00 GMT</D:getlastmodified>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            "/Carpeta con espacios" -> """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/Carpeta%20con%20espacios/</D:href>
                    <D:propstat><D:prop>
                      <D:resourcetype><D:collection/></D:resourcetype>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                  <D:response>
                    <D:href>/Carpeta%20con%20espacios/archivo%20%C3%B1%20%2B%20100%25.bin</D:href>
                    <D:propstat><D:prop>
                      <D:displayname>archivo ñ + 100%.bin</D:displayname>
                      <D:resourcetype/>
                      <D:getcontentlength>${payloadBytes.size}</D:getcontentlength>
                      <D:getcontenttype>application/octet-stream</D:getcontenttype>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            "/Carpeta con espacios/archivo ñ + 100%.bin" -> """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/Carpeta%20con%20espacios/archivo%20%C3%B1%20%2B%20100%25.bin</D:href>
                    <D:propstat><D:prop>
                      <D:displayname>archivo ñ + 100%.bin</D:displayname>
                      <D:resourcetype/>
                      <D:getcontentlength>${payloadBytes.size}</D:getcontentlength>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            "/empty.txt" -> """
                <?xml version="1.0" encoding="utf-8"?>
                <D:multistatus xmlns:D="DAV:">
                  <D:response>
                    <D:href>/empty.txt</D:href>
                    <D:propstat><D:prop>
                      <D:displayname>empty.txt</D:displayname>
                      <D:resourcetype/>
                      <D:getcontentlength>0</D:getcontentlength>
                      <D:getcontenttype>text/plain</D:getcontenttype>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>
                  </D:response>
                </D:multistatus>
            """.trimIndent()
            else -> {
                ex.sendResponseHeaders(404, -1)
                return
            }
        }
        val bytes = xml.toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/xml; charset=utf-8")
        ex.sendResponseHeaders(207, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun handleFile(ex: HttpExchange, method: String, bytes: ByteArray, contentType: String) {
        ex.responseHeaders.set("Content-Type", contentType)
        ex.responseHeaders.set("Accept-Ranges", "bytes")
        ex.responseHeaders.set("Last-Modified", "Wed, 02 Dec 2026 12:30:00 GMT")

        if (method == "HEAD") {
            ex.responseHeaders.set("Content-Length", bytes.size.toString())
            ex.sendResponseHeaders(200, -1)
            return
        }

        val rangeHeader = ex.requestHeaders.getFirst("Range")
        if (rangeHeader != null) {
            rangeRequestsSeen.incrementAndGet()
            if (ignoreRangeAndReturn200) {
                ex.responseHeaders.set("Content-Length", bytes.size.toString())
                ex.sendResponseHeaders(200, bytes.size.toLong())
                // Intentionally don't flush huge body if client rejects cleanly right after headers
                ex.responseBody.use { out ->
                    out.write(bytes, 0, minOf(1024, bytes.size))
                }
                return
            }

            val spec = rangeHeader.removePrefix("bytes=").split('-')
            val start = spec[0].toInt()
            val endRequested = spec.getOrNull(1)?.takeIf { it.isNotEmpty() }?.toInt() ?: (bytes.size - 1)
            if (bytes.isEmpty() || start >= bytes.size) {
                ex.responseHeaders.set("Content-Range", "bytes */${bytes.size}")
                ex.sendResponseHeaders(416, -1)
                return
            }
            val end = minOf(endRequested, bytes.size - 1)
            val slice = bytes.copyOfRange(start, end + 1)
            if (sendBrokenContentRange) {
                ex.responseHeaders.set("Content-Range", "bytes 0-${slice.size - 1}/${bytes.size}")
            } else {
                ex.responseHeaders.set("Content-Range", "bytes $start-$end/${bytes.size}")
            }
            ex.sendResponseHeaders(206, slice.size.toLong())
            totalBytesWrittenByServer.addAndGet(slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
            return
        }

        ex.responseHeaders.set("Content-Length", bytes.size.toString())
        ex.sendResponseHeaders(200, bytes.size.toLong())
        totalBytesWrittenByServer.addAndGet(bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    @Test
    fun webDavPropfind_listsDirectoriesAndUnicodeFiles_andExcludesSelf() {
        val ep = endpoint(ServerProtocol.WEBDAV)
        val rootChildren = client.listChildren(ep, "")
        assertEquals(2, rootChildren.size)
        assertTrue(rootChildren[0].isDir)
        assertEquals("Carpeta con espacios", rootChildren[0].name)
        assertFalse(rootChildren[1].isDir)
        assertEquals("big.bin", rootChildren[1].name)
        assertEquals(payloadBytes.size.toLong(), rootChildren[1].sizeBytes)
        assertTrue(rootChildren[1].lastModifiedMs > 0L)

        val nested = client.listChildren(ep, "Carpeta con espacios")
        assertEquals(1, nested.size)
        assertEquals("archivo ñ + 100%.bin", nested[0].name)
        assertEquals("Carpeta con espacios/archivo ñ + 100%.bin", nested[0].relativePath)
    }

    @Test
    fun httpDirectoryListing_filtersParentAndExternalLinks_andPreservesPlusAndUnicode() {
        val ep = endpoint(ServerProtocol.HTTP)
        val children = client.listChildren(ep, "")
        assertEquals(3, children.size)
        assertEquals("Carpeta con espacios", children[0].name)
        assertTrue(children[0].isDir)
        assertEquals("big.bin", children[1].name)
        assertEquals("Notas C++ año.txt", children[2].name)

        // HEAD on directory redirect resolves cleanly to isDir = true
        val dirStat = client.stat(ep, "Carpeta con espacios", "HTTP — Loopback")
        assertTrue(dirStat.isDir)
    }

    @Test
    fun randomOffsetAndPartialReads_useHttpRangeWithoutFullDownload() {
        val ep = endpoint(ServerProtocol.WEBDAV)
        val callback = RemoteRangeProxyCallback(
            endpoint = ep,
            relativePath = "Carpeta con espacios/archivo ñ + 100%.bin",
            rootDisplayName = "WebDAV — Loopback",
            httpClient = client,
            initialKnownSize = -1L,
            useOpenEndedStreaming = false,
        )

        assertEquals(payloadSize.toLong(), callback.onGetSize())

        // Read from offset 0 (small slice)
        val headBuf = ByteArray(128)
        assertEquals(128, callback.onRead(0L, 128, headBuf))
        assertArrayEquals(payloadBytes.copyOfRange(0, 128), headBuf)

        // Seek straight into middle offset
        val midOffset = 180_000
        val midBuf = ByteArray(512)
        assertEquals(512, callback.onRead(midOffset.toLong(), 512, midBuf))
        assertArrayEquals(payloadBytes.copyOfRange(midOffset, midOffset + 512), midBuf)

        // Partial tail read past EOF
        val tailOffset = payloadSize - 37
        val tailBuf = ByteArray(200)
        assertEquals(37, callback.onRead(tailOffset.toLong(), 200, tailBuf))
        assertArrayEquals(payloadBytes.copyOfRange(tailOffset, payloadSize), tailBuf.copyOfRange(0, 37))

        // EOF beyond end returns 0
        assertEquals(0, callback.onRead(payloadSize.toLong(), 64, tailBuf))
        assertEquals(0, callback.onRead(payloadSize.toLong() + 5000L, 64, tailBuf))

        // Prove server NEVER sent the full 256 KiB file
        assertEquals(3, rangeRequestsSeen.get())
        assertEquals((128 + 512 + 37).toLong(), totalBytesWrittenByServer.get())

        val probe = client.probeRangeSupport(ep, "big.bin")
        assertTrue(probe.acceptsRanges)
        assertEquals(206, probe.statusCode)
        assertEquals(1, probe.bytesReturned)
        assertEquals(payloadSize.toLong(), probe.contentRange?.totalLength)

        callback.onRelease()
    }

    @Test
    fun serverIgnoringRangeWith200Ok_isStrictlyRejected() {
        ignoreRangeAndReturn200 = true
        val ep = endpoint(ServerProtocol.HTTP)
        val callback = RemoteRangeProxyCallback(
            endpoint = ep,
            relativePath = "big.bin",
            rootDisplayName = "HTTP — Loopback",
            httpClient = client,
            initialKnownSize = payloadSize.toLong(),
        )
        val buf = ByteArray(256)
        try {
            callback.onRead(1024L, 256, buf)
            fail("Expected ErrnoException(ENOTSUP) when server returns 200 OK instead of 206")
        } catch (e: ErrnoException) {
            assertEquals(OsConstants.ENOTSUP, e.errno)
        }
        // Probe also accurately reports false
        val probe = client.probeRangeSupport(ep, "big.bin")
        assertFalse(probe.acceptsRanges)
        assertEquals(200, probe.statusCode)
    }

    @Test
    fun mismatchedContentRange_isRejected() {
        sendBrokenContentRange = true
        val ep = endpoint(ServerProtocol.HTTP)
        val buf = ByteArray(100)
        try {
            client.readRange(ep, "big.bin", 500L, 100, buf, payloadSize.toLong())
            fail("Expected SafRangeNotSupportedException for mismatched Content-Range")
        } catch (_: SafRangeNotSupportedException) {
            // expected
        }
    }

    @Test
    fun emptyZeroByteFile_and416Eof_returnZeroCleanly() {
        val ep = endpoint(ServerProtocol.HTTP)
        val callback = RemoteRangeProxyCallback(
            endpoint = ep,
            relativePath = "empty.txt",
            rootDisplayName = "HTTP — Loopback",
            httpClient = client,
            initialKnownSize = 0L,
        )
        assertEquals(0L, callback.onGetSize())
        assertEquals(0, callback.onRead(0L, 64, ByteArray(64)))

        // Also test when size is unknown (so server actually returns 416 Content-Range: bytes */0)
        val unknownSizeRead = client.readRange(ep, "empty.txt", 0L, 64, ByteArray(64), expectedTotalSize = null)
        assertEquals(0, unknownSizeRead)
    }

    @Test
    fun basicAuth_isEnforcedAndZeroesPasswordCharArray() {
        val pass = "clave-secreta-2026"
        val expected = "Basic " + Base64.getEncoder().encodeToString("kiwa:$pass".toByteArray(StandardCharsets.UTF_8))
        requiredAuthHeader = expected

        // Without credentials -> EACCES / SafAuthException
        val unauthEp = endpoint(ServerProtocol.WEBDAV, password = null)
        try {
            client.listChildren(unauthEp, "")
            fail("Expected SafAuthException without credentials")
        } catch (_: SafAuthException) {
            // expected
        }

        // With credentials -> succeeds and password CharArray is wiped
        val passChars = pass.toCharArray()
        val cfg = LocalServerConfig(
            id = 1L,
            name = "Privado",
            protocol = ServerProtocol.WEBDAV,
            remoteName = "gdrive",
            listenAddress = "127.0.0.1",
            port = port,
            authEnabled = true,
            authUsername = "kiwa",
        )
        val authEp = SafHttpRangeClient.resolveLoopbackEndpoint(cfg, "127.0.0.1:$port", passChars)
        assertTrue(passChars.all { it == '\u0000' })
        assertFalse(authEp.baseHttpUrl.toString().contains(pass))

        val children = client.listChildren(authEp, "")
        assertEquals(2, children.size)

        // Proxy callback also maps 401 -> EACCES
        val unauthCallback = RemoteRangeProxyCallback(unauthEp, "big.bin", "WebDAV", client, payloadSize.toLong())
        try {
            unauthCallback.onRead(0L, 64, ByteArray(64))
            fail("Expected ErrnoException(EACCES)")
        } catch (e: ErrnoException) {
            assertEquals(OsConstants.EACCES, e.errno)
        }
    }

    @Test
    fun writeIsReadOnly_connectionErrorMapsToEio_andReleaseCancelsInFlight() {
        val ep = endpoint(ServerProtocol.HTTP)
        val callback = RemoteRangeProxyCallback(ep, "slow.bin", "HTTP", client, payloadSize.toLong())

        try {
            callback.onWrite(0L, 4, byteArrayOf(1, 2, 3, 4))
            fail("Expected ErrnoException(EROFS)")
        } catch (e: ErrnoException) {
            assertEquals(OsConstants.EROFS, e.errno)
        }

        // Release cancels an in-flight request promptly
        slowStreamLatch = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        val future: Future<Int> = pool.submit<Int> {
            callback.onRead(0L, 16, ByteArray(16))
        }
        Thread.sleep(150)
        callback.onRelease()
        assertTrue(callback.isReleased)
        try {
            future.get(3, TimeUnit.SECONDS)
            fail("Expected canceled ErrnoException after onRelease()")
        } catch (e: Exception) {
            val cause = e.cause
            assertTrue("Expected ErrnoException, got $cause", cause is ErrnoException)
            val errno = (cause as ErrnoException).errno
            assertTrue(errno == OsConstants.ECANCELED || errno == OsConstants.EIO)
        } finally {
            slowStreamLatch?.countDown()
            pool.shutdownNow()
        }

        // Subsequent reads after release return EBADF
        try {
            callback.onRead(0L, 16, ByteArray(16))
            fail("Expected ErrnoException(EBADF) after release")
        } catch (e: ErrnoException) {
            assertEquals(OsConstants.EBADF, e.errno)
        }

        // Connection refused (stopped server) maps cleanly to EIO
        server.stop(0)
        val deadCb = RemoteRangeProxyCallback(ep, "big.bin", "HTTP", client, payloadSize.toLong())
        try {
            deadCb.onRead(0L, 16, ByteArray(16))
            fail("Expected ErrnoException(EIO) on connection refused")
        } catch (e: ErrnoException) {
            assertEquals(OsConstants.EIO, e.errno)
        }
        assertEquals(0, deadCb.activeCallCount)
    }

    @Test
    fun concurrentReads_acrossMultipleThreadsReturnExactSlices() {
        val ep = endpoint(ServerProtocol.HTTP)
        val callback = RemoteRangeProxyCallback(
            endpoint = ep,
            relativePath = "big.bin",
            rootDisplayName = "HTTP — Loopback",
            httpClient = client,
            initialKnownSize = payloadSize.toLong(),
            useOpenEndedStreaming = false,
        )
        val threadCount = 8
        val pool = Executors.newFixedThreadPool(threadCount)
        val startGate = CountDownLatch(1)
        val futures = (0 until threadCount).map { idx ->
            pool.submit<Pair<Int, ByteArray>> {
                startGate.await(2, TimeUnit.SECONDS)
                val offset = idx * 24_576
                val len = 4_096
                val buf = ByteArray(len)
                val read = callback.onRead(offset.toLong(), len, buf)
                assertEquals(len, read)
                offset to buf
            }
        }
        startGate.countDown()
        try {
            for (future in futures) {
                val (offset, actual) = future.get(10, TimeUnit.SECONDS)
                assertArrayEquals(payloadBytes.copyOfRange(offset, offset + actual.size), actual)
            }
            assertEquals(0, callback.activeCallCount)
            assertEquals((threadCount * 4_096).toLong(), totalBytesWrittenByServer.get())
        } finally {
            callback.onRelease()
            pool.shutdownNow()
        }
    }

    @Test
    fun missingFile_throwsFileNotFoundException() {
        val ep = endpoint(ServerProtocol.HTTP)
        val buf = ByteArray(16)
        try {
            client.readRange(ep, "no_existe.bin", 0L, 16, buf, null)
            fail("Expected FileNotFoundException")
        } catch (_: FileNotFoundException) {
            // expected
        }
        assertNotNull(SafHttpRangeClient.parseContentRange("bytes 10-19/100"))
        assertEquals(null, SafHttpRangeClient.parseContentRange("items 10-19/100"))
    }
}
