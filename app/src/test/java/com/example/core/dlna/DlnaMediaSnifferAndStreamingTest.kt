package com.example.core.dlna

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DlnaMediaSnifferAndStreamingTest {

    @Test
    fun sniffer_parsesSyntheticMp4H264Aac_andFlagsAv1() {
        val sniffer = DlnaMediaSniffer()
        val mp4Bytes = buildSyntheticMp4(videoFourCc = "avc1", audioFourCc = "mp4a", width = 1920, height = 1080, durationSec = 95)
        val res = sniffer.inspectHeaderBytes(mp4Bytes, "pelicula.mp4")
        assertTrue(res.headerVerified)
        assertEquals("MP4", res.containerFormat)
        assertEquals("H.264", res.videoCodec)
        assertEquals("AAC", res.audioCodec)
        assertEquals(1920, res.width)
        assertEquals(1080, res.height)
        assertEquals(95_000L, res.durationMs)
        assertEquals("AVC_MP4_HP_HD_AAC", res.dlnaProfile)
        assertTrue(res.protocolInfo.contains("DLNA.ORG_PN=AVC_MP4_HP_HD_AAC"))
        assertEquals(TvCompatibilityStatus.COMPATIBLE, res.compatibilityStatus)

        val av1Bytes = buildSyntheticMp4(videoFourCc = "av01", audioFourCc = "Opus", width = 1280, height = 720, durationSec = 30)
        val av1Res = sniffer.inspectHeaderBytes(av1Bytes, "nuevo.mp4")
        assertEquals("AV1", av1Res.videoCodec)
        assertEquals("Opus", av1Res.audioCodec)
        assertNull(av1Res.dlnaProfile)
        assertEquals(TvCompatibilityStatus.LIKELY_INCOMPATIBLE, av1Res.compatibilityStatus)
    }

    @Test
    fun sniffer_parsesSyntheticMkvAviAndMpegTs_andRefusesToGuessUnknownHeaders() {
        val sniffer = DlnaMediaSniffer()

        // MKV HEVC + DTS -> LIKELY_INCOMPATIBLE
        val mkvBytes = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) +
            "matroska V_MPEGH/ISO/HEVC A_DTS".toByteArray(Charsets.ISO_8859_1)
        val mkvRes = sniffer.inspectHeaderBytes(mkvBytes, "movie.mkv")
        assertTrue(mkvRes.headerVerified)
        assertEquals("MKV", mkvRes.containerFormat)
        assertEquals("HEVC", mkvRes.videoCodec)
        assertEquals("DTS", mkvRes.audioCodec)
        assertEquals(TvCompatibilityStatus.LIKELY_INCOMPATIBLE, mkvRes.compatibilityStatus)

        // AVI XVID + MP3 -> COMPATIBLE
        val aviBytes = buildSyntheticAvi()
        val aviRes = sniffer.inspectHeaderBytes(aviBytes, "classic.avi")
        assertTrue(aviRes.headerVerified)
        assertEquals("AVI", aviRes.containerFormat)
        assertEquals("MPEG-4", aviRes.videoCodec)
        assertEquals("MP3", aviRes.audioCodec)
        assertEquals(640, aviRes.width)
        assertEquals(360, aviRes.height)
        assertEquals(TvCompatibilityStatus.COMPATIBLE, aviRes.compatibilityStatus)

        // MPEG-TS H.264 + AAC -> COMPATIBLE
        val tsBytes = buildSyntheticMpegTs()
        val tsRes = sniffer.inspectHeaderBytes(tsBytes, "tv.ts")
        assertTrue(tsRes.headerVerified)
        assertEquals("MPEG-TS", tsRes.containerFormat)
        assertEquals("H.264", tsRes.videoCodec)
        assertEquals("AAC", tsRes.audioCodec)
        assertEquals("AVC_TS_MP_HD_AAC_MULT5", tsRes.dlnaProfile)

        // Random bytes with ".mkv" extension MUST NOT claim a codec or DLNA profile!
        val unknown = sniffer.inspectHeaderBytes(ByteArray(64) { 0x42 }, "unknown.mkv")
        assertFalse(unknown.headerVerified)
        assertNull(unknown.videoCodec)
        assertNull(unknown.audioCodec)
        assertNull(unknown.dlnaProfile)
        assertEquals(TvCompatibilityStatus.UNKNOWN, unknown.compatibilityStatus)
        assertFalse(unknown.protocolInfo.contains("DLNA.ORG_PN="))
    }

    @Test
    fun diagnosticProbe_fetchesRootDescSoapBrowseAndUsesBoundedRangeRequests() = runTest {
        val fakeMp4 = buildSyntheticMp4("avc1", "mp4a", 1280, 720, 120)
        // Pretend the file is huge (50 MB) — probe must ONLY request a bounded Range!
        val virtualFileSize = 50L * 1024L * 1024L
        val lastRangeHeader = AtomicReference<String?>(null)
        val requestCount = AtomicInteger(0)

        val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        val baseUrl = "http://127.0.0.1:$port"

        val serverThread = thread(isDaemon = true) {
            while (!serverSocket.isClosed) {
                val client = runCatching { serverSocket.accept() }.getOrNull() ?: break
                runCatching {
                    client.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(' ')
                        val method = parts.getOrNull(0) ?: "GET"
                        val path = parts.getOrNull(1) ?: "/"
                        val headers = mutableMapOf<String, String>()
                        var line = reader.readLine()
                        while (!line.isNullOrEmpty()) {
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                            }
                            line = reader.readLine()
                        }
                        val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                        if (contentLen > 0) {
                            val buf = CharArray(contentLen)
                            reader.read(buf, 0, contentLen)
                        }
                        requestCount.incrementAndGet()
                        val out = sock.getOutputStream()
                        when {
                            path == "/rootDesc.xml" -> {
                                val xml = DlnaDeviceXml.buildRootDescriptionXml(
                                    uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
                                    friendlyName = "TestDLNA",
                                )
                                val body = xml.toByteArray(Charsets.UTF_8)
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                            path == "/ctl" -> {
                                val entry = DlnaSoapProtocol.DidlEntry(
                                    objectId = DlnaSoapProtocol.stableObjectIdForPath("/sample.mp4"),
                                    parentId = "0",
                                    title = "sample.mp4",
                                    isContainer = false,
                                    upnpClass = "object.item.videoItem",
                                    resourceUrl = "$baseUrl/r/sample.mp4",
                                    protocolInfo = DlnaProtocolInfo.buildProtocolInfo("video/mp4"),
                                    sizeBytes = virtualFileSize,
                                )
                                val soap = DlnaSoapProtocol.buildBrowseResponseEnvelope(listOf(entry), 0, 25)
                                val body = soap.toByteArray(Charsets.UTF_8)
                                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray())
                                out.write(body)
                            }
                            path == "/r/sample.mp4" -> {
                                val range = headers["range"]
                                lastRangeHeader.set(range)
                                val parsed = DlnaSoapProtocol.parseByteRangeHeader(range, virtualFileSize)
                                if (parsed is DlnaSoapProtocol.RangeParseResult.Satisfiable) {
                                    val sliceLen = minOf(parsed.contentLength.toInt(), fakeMp4.size)
                                    val header = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Type: video/mp4\r\n" +
                                        "Accept-Ranges: bytes\r\n" +
                                        "Content-Range: bytes ${parsed.start}-${parsed.start + sliceLen - 1}/$virtualFileSize\r\n" +
                                        "Content-Length: $sliceLen\r\n\r\n"
                                    out.write(header.toByteArray())
                                    if (method != "HEAD") out.write(fakeMp4, 0, sliceLen)
                                } else {
                                    out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\n\r\n".toByteArray())
                                }
                            }
                            else -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        }
                        out.flush()
                    }
                }
            }
        }

        try {
            val probe = DlnaDiagnosticProbe()
            val report = probe.probeServer(baseUrl)
            assertTrue(report.reachable)
            assertEquals("TestDLNA", report.friendlyName)
            assertTrue(report.hasContentDirectory)
            assertTrue(report.hasConnectionManager)
            assertEquals(1, report.rootItemCount)
            assertEquals(1, report.inspectedMedia.size)
            val media = report.inspectedMedia.first()
            assertEquals("H.264", media.videoCodec)
            assertEquals("AAC", media.audioCodec)
            assertEquals(TvCompatibilityStatus.COMPATIBLE, media.compatibilityStatus)
            assertNotNull(lastRangeHeader.get())
            assertTrue(lastRangeHeader.get()!!.startsWith("bytes=0-"))
            assertTrue(requestCount.get() >= 3)
        } finally {
            serverSocket.close()
            serverThread.interrupt()
        }
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(payload.size + 8)
        val bb = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(payload.size + 8)
        out.write(bb.array(), 0, 4)
        out.write(type.toByteArray(Charsets.ISO_8859_1), 0, 4)
        out.write(payload)
        return out.toByteArray()
    }

    private fun buildSyntheticMp4(
        videoFourCc: String,
        audioFourCc: String,
        width: Int,
        height: Int,
        durationSec: Int,
    ): ByteArray {
        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isommp41".toByteArray(Charsets.ISO_8859_1))

        val mvhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // version 0 + flags
            putInt(0) // creation
            putInt(0) // modification
            putInt(1000) // timescale
            putInt(durationSec * 1000) // duration
            putInt(0x00010000)
        }.array()

        val tkhd = ByteBuffer.allocate(84).order(ByteOrder.BIG_ENDIAN).apply {
            position(76)
            putInt(width shl 16)
            putInt(height shl 16)
        }.array()

        val stsdPayload = ByteArrayOutputStream().apply {
            write(ByteArray(8)) // version/flags + entry count
            val vEntry = ByteArrayOutputStream().apply {
                val hdr = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(16).array()
                write(hdr, 0, 4)
                write(videoFourCc.toByteArray(Charsets.ISO_8859_1), 0, 4)
                write(ByteArray(8))
            }.toByteArray()
            val aEntry = ByteArrayOutputStream().apply {
                val hdr = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putInt(16).array()
                write(hdr, 0, 4)
                write(audioFourCc.toByteArray(Charsets.ISO_8859_1), 0, 4)
                write(ByteArray(8))
            }.toByteArray()
            write(vEntry)
            write(aEntry)
        }.toByteArray()

        val moovPayload = box("mvhd", mvhd) +
            box("trak", box("tkhd", tkhd) + box("mdia", box("minf", box("stbl", box("stsd", stsdPayload)))))
        return ftyp + box("moov", moovPayload)
    }

    private fun buildSyntheticAvi(): ByteArray {
        val avihPayload = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(40000) // 25 fps
            position(16)
            putInt(250) // 10 seconds
            position(32)
            putInt(640)
            putInt(360)
        }.array()
        val avih = ByteArrayOutputStream().apply {
            write("avih".toByteArray(Charsets.ISO_8859_1))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(avihPayload.size).array())
            write(avihPayload)
        }.toByteArray()
        val strf = ByteArrayOutputStream().apply {
            write("strf".toByteArray(Charsets.ISO_8859_1))
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(16).array())
            write(ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putShort(0x0055).array())
        }.toByteArray()
        return "RIFF\u0000\u0000\u0000\u0000AVI ".toByteArray(Charsets.ISO_8859_1) +
            avih + "XVID".toByteArray(Charsets.ISO_8859_1) +
            "auds".toByteArray(Charsets.ISO_8859_1) + strf
    }

    private fun buildSyntheticMpegTs(): ByteArray {
        val out = ByteArray(188 * 3)
        // Packet 0: PAT pointing to PMT PID 0x0100
        out[0] = 0x47
        out[1] = 0x40 // PUSI, PID 0
        out[2] = 0x00
        out[3] = 0x10 // payload only
        out[4] = 0x00 // pointer field
        out[5] = 0x00 // table_id PAT
        out[6] = 0xB0.toByte()
        out[7] = 13 // section length
        out[13] = 0x00; out[14] = 0x01 // program 1
        out[15] = 0xE1.toByte(); out[16] = 0x00 // PMT PID 0x0100

        // Packet 1: PMT PID 0x0100 with H.264 (0x1B) and AAC (0x0F)
        val p1 = 188
        out[p1] = 0x47
        out[p1 + 1] = 0x41 // PUSI, PID 0x0100
        out[p1 + 2] = 0x00
        out[p1 + 3] = 0x10
        out[p1 + 4] = 0x00 // pointer field
        out[p1 + 5] = 0x02 // table_id PMT
        out[p1 + 6] = 0xB0.toByte()
        out[p1 + 7] = 23 // section length
        out[p1 + 15] = 0xF0.toByte(); out[p1 + 16] = 0x00 // program_info_length 0
        // ES 1: H.264
        out[p1 + 17] = 0x1B; out[p1 + 18] = 0xE1.toByte(); out[p1 + 19] = 0x01; out[p1 + 20] = 0xF0.toByte(); out[p1 + 21] = 0x00
        // ES 2: AAC
        out[p1 + 22] = 0x0F; out[p1 + 23] = 0xE1.toByte(); out[p1 + 24] = 0x02; out[p1 + 25] = 0xF0.toByte(); out[p1 + 26] = 0x00

        // Packet 2: sync byte for TS detection
        out[376] = 0x47
        return out
    }
}
