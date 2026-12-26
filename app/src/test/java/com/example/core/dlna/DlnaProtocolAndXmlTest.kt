package com.example.core.dlna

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
class DlnaProtocolAndXmlTest {

    @Test
    fun deviceXml_escapesSpecialChars_andParsesRoundTrip() {
        val uuid = DlnaDeviceXml.generateStableUuid()
        val xml = DlnaDeviceXml.buildRootDescriptionXml(
            uuid = uuid,
            friendlyName = """Sala "Cine" & <TV> '4K'""",
        )
        assertTrue(xml.contains("""<?xml version="1.0" encoding="utf-8"?>"""))
        assertTrue(xml.contains("urn:schemas-upnp-org:device:MediaServer:1"))
        assertTrue(xml.contains("&amp;"))
        assertTrue(xml.contains("&lt;TV&gt;"))
        assertTrue(xml.contains("&quot;Cine&quot;"))
        assertTrue(xml.contains("&apos;4K&apos;"))
        assertTrue(xml.contains("<UDN>uuid:$uuid</UDN>"))
        assertFalse(xml.contains("&#34;"))
        assertFalse(xml.contains("&#39;"))

        val parsed = DlnaDeviceXml.parseRootDescription(xml)
        assertEquals("""Sala "Cine" & <TV> '4K'""", parsed.friendlyName)
        assertEquals("uuid:$uuid", parsed.udn)
        assertTrue(parsed.hasContentDirectory)
        assertTrue(parsed.hasConnectionManager)

        // Upstream rclone v1.76.1 MD5 UUID is deterministic and valid UUID layout (8-4-4-4-12)
        val rcloneUuid1 = DlnaDeviceXml.computeRcloneMd5Uuid("KiwaTV")
        val rcloneUuid2 = DlnaDeviceXml.computeRcloneMd5Uuid("KiwaTV")
        val rcloneUuidOther = DlnaDeviceXml.computeRcloneMd5Uuid("KiwaTV-2")
        assertEquals(rcloneUuid1, rcloneUuid2)
        assertTrue(rcloneUuid1 != rcloneUuidOther)
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(rcloneUuid1))
    }

    @Test
    fun ssdp_parsesMSearch_matchesTargets_andBuildsNotifyAliveAndByebye() {
        val mSearchRaw =
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 3\r\n" +
                "ST: ssdp:all\r\n\r\n"
        val parsed = DlnaSsdpProtocol.parseMSearch(mSearchRaw)
        assertNotNull(parsed)
        assertEquals("ssdp:all", parsed!!.searchTarget)
        assertEquals(3, parsed.maxWaitSeconds)

        // Invalid MAN rejected
        assertNull(DlnaSsdpProtocol.parseMSearch("M-SEARCH * HTTP/1.1\r\nMAN: \"wrong\"\r\nST: ssdp:all\r\n\r\n"))

        val uuid = "12345678-1234-1234-1234-1234567890ab"
        val location = "http://192.168.1.50:7879/rootDesc.xml"
        val targets = DlnaSsdpProtocol.matchingTargetsFor(uuid, "ssdp:all")
        assertTrue(targets.contains("upnp:rootdevice"))
        assertTrue(targets.contains(DlnaDeviceXml.MEDIA_SERVER_DEVICE_TYPE))
        assertTrue(targets.contains("uuid:$uuid"))

        val resp = DlnaSsdpProtocol.buildMSearchResponse(uuid, location, DlnaDeviceXml.MEDIA_SERVER_DEVICE_TYPE, 1800)
        assertTrue(resp.startsWith("HTTP/1.1 200 OK\r\n"))
        assertTrue(resp.contains("LOCATION: $location\r\n"))
        assertTrue(resp.contains("CACHE-CONTROL: max-age=1800\r\n"))
        assertTrue(resp.contains("USN: uuid:$uuid::${DlnaDeviceXml.MEDIA_SERVER_DEVICE_TYPE}\r\n"))

        val aliveBurst = DlnaSsdpProtocol.buildNotifyBurst(uuid, location, DlnaSsdpProtocol.NotifySubtype.ALIVE, 600)
        assertTrue(aliveBurst.isNotEmpty())
        assertTrue(aliveBurst.all { it.contains("NTS: ssdp:alive") && it.contains("CACHE-CONTROL: max-age=600") })

        val byebyeBurst = DlnaSsdpProtocol.buildNotifyBurst(uuid, location, DlnaSsdpProtocol.NotifySubtype.BYEBYE)
        assertTrue(byebyeBurst.all { it.contains("NTS: ssdp:byebye") && !it.contains("LOCATION:") })
    }

    @Test
    fun soap_browsePaginationLargeDirectory_andEscapingWork() {
        val action = DlnaSoapProtocol.parseSoapActionHeader(
            """"urn:schemas-upnp-org:service:ContentDirectory:1#Browse"""",
        )
        assertEquals("ContentDirectory:1", action?.serviceType?.substringAfterLast("service:"))
        assertEquals("Browse", action?.actionName)

        val reqEnv = DlnaSoapProtocol.buildBrowseRequestEnvelope(
            objectId = "0",
            browseFlag = "BrowseDirectChildren",
            startingIndex = 50,
            requestedCount = 25,
        )
        val parsedReq = DlnaSoapProtocol.parseBrowseRequest(reqEnv)
        assertNotNull(parsedReq)
        assertEquals("0", parsedReq!!.objectId)
        assertEquals(50, parsedReq.startingIndex)
        assertEquals(25, parsedReq.requestedCount)

        // Large directory of 250 entries paginated into slice [50, 75)
        val entries = (0 until 250).map { i ->
            if (i < 5) {
                DlnaSoapProtocol.DidlEntry(
                    objectId = DlnaSoapProtocol.stableObjectIdForPath("/Carpeta $i"),
                    parentId = "0",
                    title = "Carpeta $i & <Sub>",
                    isContainer = true,
                    childCount = 3,
                )
            } else {
                DlnaSoapProtocol.DidlEntry(
                    objectId = DlnaSoapProtocol.stableObjectIdForPath("/Video_$i.mp4"),
                    parentId = "0",
                    title = "Video \"$i\" <HD>",
                    isContainer = false,
                    upnpClass = "object.item.videoItem",
                    resourceUrl = "http://192.168.1.50:7879/r/Video_$i.mp4",
                    protocolInfo = DlnaProtocolInfo.buildProtocolInfo("video/mp4"),
                    sizeBytes = 1024L * i,
                    durationMs = 125_000L,
                )
            }
        }

        val pageResp = DlnaSoapProtocol.buildBrowseResponseEnvelope(
            allEntries = entries,
            startingIndex = 50,
            requestedCount = 25,
            updateId = "42",
        )
        val parsedPage = DlnaSoapProtocol.parseBrowseResponse(pageResp)
        assertEquals(25, parsedPage.numberReturned)
        assertEquals(250, parsedPage.totalMatches)
        assertEquals("42", parsedPage.updateId)
        assertEquals(25, parsedPage.items.size)
        assertEquals("Video \"50\" <HD>", parsedPage.items.first().title)

        // Fault envelope
        val fault = DlnaSoapProtocol.buildSoapFaultEnvelope(DlnaSoapProtocol.ERR_NO_SUCH_OBJECT, "No existe <obj>")
        assertTrue(fault.contains("<errorCode>701</errorCode>"))
        assertTrue(fault.contains("No existe &lt;obj&gt;"))

        // ProtocolInfo CSV has valid 4 colon-separated parts for every entry (fixes upstream cms.go bug)
        val csvEntries = DlnaProtocolInfo.DEFAULT_PROTOCOL_INFO_CSV.split(',')
        assertTrue(csvEntries.size >= 15)
        assertTrue(csvEntries.all { it.split(':').size == 4 && it.startsWith("http-get:*:") })
    }

    @Test
    fun rangeParser_handlesStandardSuffixClampedAndUnsatisfiable() {
        val total = 1000L
        assertEquals(DlnaSoapProtocol.RangeParseResult.NoRange, DlnaSoapProtocol.parseByteRangeHeader(null, total))

        val mid = DlnaSoapProtocol.parseByteRangeHeader("bytes=100-199", total) as DlnaSoapProtocol.RangeParseResult.Satisfiable
        assertEquals(100L, mid.start)
        assertEquals(199L, mid.endInclusive)
        assertEquals(100L, mid.contentLength)
        assertEquals("bytes 100-199/1000", mid.contentRangeHeader)

        val open = DlnaSoapProtocol.parseByteRangeHeader("bytes=500-", total) as DlnaSoapProtocol.RangeParseResult.Satisfiable
        assertEquals(500L, open.start)
        assertEquals(999L, open.endInclusive)

        val suffix = DlnaSoapProtocol.parseByteRangeHeader("bytes=-120", total) as DlnaSoapProtocol.RangeParseResult.Satisfiable
        assertEquals(880L, suffix.start)
        assertEquals(999L, suffix.endInclusive)

        val clamped = DlnaSoapProtocol.parseByteRangeHeader("bytes=900-99999", total) as DlnaSoapProtocol.RangeParseResult.Satisfiable
        assertEquals(999L, clamped.endInclusive)

        val bad = DlnaSoapProtocol.parseByteRangeHeader("bytes=1500-2000", total)
        assertTrue(bad is DlnaSoapProtocol.RangeParseResult.Unsatisfiable)
        assertEquals("bytes */1000", (bad as DlnaSoapProtocol.RangeParseResult.Unsatisfiable).contentRangeHeader)
    }

    @Test
    fun clientTracker_observesRealRcloneDlnaLogLines_andCapsMemory() {
        val tracker = DlnaClientTracker(maxClients = 32)
        tracker.observeEngineLog(
            """/ctl 192.168.1.40:54321 POST 200 "urn:schemas-upnp-org:service:ContentDirectory:1#Browse"""",
            nowMs = 1000L,
        )
        tracker.observeEngineLog(
            """/r/pelicula.mkv 192.168.1.40:54322 GET 206 """,
            nowMs = 2000L,
        )
        tracker.observeEngineLog(
            """unrelated log line without http path""",
            nowMs = 3000L,
        )
        assertEquals(1, tracker.clients.value.size)
        val client = tracker.clients.value.first()
        assertEquals("192.168.1.40", client.ipAddress)
        assertEquals(2, client.requestCount)
        assertEquals("GET", client.lastMethod)

        // Verify ring buffer cap at 32 devices
        for (i in 1..40) {
            tracker.observeEngineLog("/rootDesc.xml 192.168.1.$i:50000 GET 200", nowMs = 3000L + i)
        }
        assertEquals(32, tracker.clients.value.size)
        assertEquals("192.168.1.40", tracker.clients.value.first().ipAddress)
        tracker.clear()
        assertTrue(tracker.clients.value.isEmpty())
    }
}
