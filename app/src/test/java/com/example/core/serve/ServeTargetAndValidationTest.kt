package com.example.core.serve

import com.example.core.security.LogSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServeTargetAndValidationTest {

    @Test
    fun buildFsTarget_singleRemoteAndSubfolder_supportsCryptAndUnion() {
        val rootCfg = LocalServerConfig(
            name = "CryptRoot",
            targetMode = ServeTargetMode.SINGLE_REMOTE,
            remoteName = "mi_crypt:",
            remotePath = "/",
        )
        assertEquals("mi_crypt:", ServeTargetBuilder.buildFsTarget(rootCfg).getOrThrow())

        val subCfg = LocalServerConfig(
            name = "UnionMovies",
            targetMode = ServeTargetMode.SINGLE_REMOTE,
            remoteName = "mi_union",
            remotePath = "/Películas/4K/",
        )
        assertEquals("mi_union:Películas/4K", ServeTargetBuilder.buildFsTarget(subCfg).getOrThrow())
    }

    @Test
    fun buildFsTarget_rejectsPathTraversal() {
        val badCfg = LocalServerConfig(
            name = "Bad",
            targetMode = ServeTargetMode.SINGLE_REMOTE,
            remoteName = "gdrive",
            remotePath = "movies/../../etc",
        )
        assertTrue(ServeTargetBuilder.buildFsTarget(badCfg).isFailure)
    }

    @Test
    fun buildFsTarget_combineAndUnionGroupings_escapeSpacesAndQuotes() {
        val combineCfg = LocalServerConfig(
            name = "Media",
            targetMode = ServeTargetMode.GROUPING_COMBINE,
            sources = listOf(
                ServerSource(mountName = "Cine", remoteName = "gdrive", remotePath = "Videos/Cine"),
                ServerSource(mountName = "Series TV", remoteName = "s3", remotePath = "Bob's Shows"),
            ),
        )
        val combineFs = ServeTargetBuilder.buildFsTarget(combineCfg).getOrThrow()
        assertEquals(
            ":combine,upstreams='Cine=gdrive:Videos/Cine \"Series TV=s3:Bob''s Shows\"':",
            combineFs,
        )

        val unionCfg = LocalServerConfig(
            name = "Merged",
            targetMode = ServeTargetMode.GROUPING_UNION,
            sources = listOf(
                ServerSource(mountName = "a", remoteName = "cloud1", remotePath = "Media"),
                ServerSource(mountName = "b", remoteName = "cloud2", remotePath = "My Media"),
            ),
        )
        val unionFs = ServeTargetBuilder.buildFsTarget(unionCfg).getOrThrow()
        assertEquals(
            ":union,upstreams='cloud1:Media \"cloud2:My Media\"':",
            unionFs,
        )
    }

    @Test
    fun buildFsTarget_combineRejectsDuplicateMountsAndSingleSource() {
        val singleSource = LocalServerConfig(
            name = "OnlyOne",
            targetMode = ServeTargetMode.GROUPING_COMBINE,
            sources = listOf(ServerSource(mountName = "A", remoteName = "gdrive")),
        )
        assertTrue(ServeTargetBuilder.buildFsTarget(singleSource).isFailure)

        val duplicateMounts = LocalServerConfig(
            name = "Dup",
            targetMode = ServeTargetMode.GROUPING_COMBINE,
            sources = listOf(
                ServerSource(mountName = "Fotos", remoteName = "gdrive"),
                ServerSource(mountName = "fotos", remoteName = "onedrive"),
            ),
        )
        assertTrue(ServeTargetBuilder.buildFsTarget(duplicateMounts).isFailure)
    }

    @Test
    fun buildServeStartParams_defaultsReadOnlyStreamingAndRedactsPassword() {
        val roCfg = LocalServerConfig(
            name = "KodiRO",
            protocol = ServerProtocol.WEBDAV,
            remoteName = "gdrive",
            remotePath = "Peliculas",
            listenAddress = "127.0.0.1",
            port = 8080,
            readOnly = true,
            authEnabled = true,
            authUsername = "kodi",
            hasStoredPassword = true,
            vfsCachePreset = VfsCachePreset.STREAM_OFF,
        )
        val pass = "s3cr3t!".toCharArray()
        val params = ServeTargetBuilder.buildServeStartParams(roCfg, pass).getOrThrow()
        assertEquals("webdav", params.getString("type"))
        assertEquals("gdrive:Peliculas", params.getString("fs"))
        assertEquals("127.0.0.1:8080", params.getString("addr"))
        assertTrue(params.getBoolean("read_only"))
        assertFalse(params.getBoolean("no_seek"))
        assertEquals("off", params.getString("vfs_cache_mode"))
        assertEquals("0s", params.getString("server_read_timeout"))
        assertEquals("0s", params.getString("server_write_timeout"))
        assertEquals("kodi", params.getString("user"))
        assertEquals("s3cr3t!", params.getString("pass"))

        val redacted = ServeTargetBuilder.redactParamsForLog(params)
        assertEquals("[REDACTED]", redacted.getString("pass"))
        assertFalse(LogSanitizer.sanitize(params.toString()).contains("s3cr3t!"))
        assertFalse(LogSanitizer.sanitize("""{"basic_pass":"abc123","htpasswd":"xyz"}""").contains("abc123"))

        // Read-write WebDAV automatically upgrades "off" cache mode to "writes"
        val rwCfg = roCfg.copy(readOnly = false, authEnabled = false)
        val rwParams = ServeTargetBuilder.buildServeStartParams(rwCfg, null).getOrThrow()
        assertFalse(rwParams.getBoolean("read_only"))
        assertEquals("writes", rwParams.getString("vfs_cache_mode"))
    }

    @Test
    fun validator_detectsPortConflictsLoopbackWarningsAndPlannedProtocols() {
        val existing = LocalServerConfig(
            id = 1,
            name = "Existing",
            protocol = ServerProtocol.WEBDAV,
            remoteName = "gdrive",
            listenAddress = "0.0.0.0",
            port = 8080,
        )
        val conflicting = LocalServerConfig(
            id = 2,
            name = "Conflict",
            protocol = ServerProtocol.HTTP,
            remoteName = "gdrive",
            listenAddress = "127.0.0.1",
            port = 8080,
        )
        val conflictRes = ServerValidator.validate(conflicting, listOf(existing))
        assertFalse(conflictRes.isValid)
        assertTrue(conflictRes.errors.any { it.contains("Conflicto de puerto 8080") })

        val lanNoAuth = LocalServerConfig(
            id = 3,
            name = "LanNoAuth",
            protocol = ServerProtocol.HTTP,
            remoteName = "gdrive",
            listenAddress = "192.168.1.40",
            port = 8081,
            authEnabled = false,
        )
        val lanRes = ServerValidator.validate(lanNoAuth, emptyList())
        assertTrue(lanRes.isValid)
        assertTrue(lanRes.warnings.any { it.contains("sin contraseña") })

        val plannedFtp = lanNoAuth.copy(protocol = ServerProtocol.FTP)
        val ftpRes = ServerValidator.validate(plannedFtp, emptyList())
        assertFalse(ftpRes.isValid)
        assertTrue(ftpRes.errors.any { it.contains("FTP") })

        // Privileged port rejected
        val lowPort = lanNoAuth.copy(port = 80)
        assertFalse(ServerValidator.validate(lowPort, emptyList()).isValid)

        // URLs never embed passwords
        val urls = ServeTargetBuilder.buildAccessUrls(
            lanNoAuth.copy(listenAddress = "0.0.0.0", authEnabled = true, authUsername = "kodi"),
            listOf("192.168.1.25"),
        )
        assertEquals(listOf("http://kodi@127.0.0.1:8081/", "http://kodi@192.168.1.25:8081/"), urls)
    }

    @Test
    fun dlna_buildsOfficialRcloneParamsWithoutHttpOnlyKeys_andEnforcesLanOnly() {
        val dlnaCfg = LocalServerConfig(
            id = 10,
            name = "TV Salón",
            protocol = ServerProtocol.DLNA,
            targetMode = ServeTargetMode.GROUPING_COMBINE,
            sources = listOf(
                ServerSource(mountName = "Cine", remoteName = "crypt_movies", remotePath = "HD"),
                ServerSource(mountName = "Fotos", remoteName = "gdrive", remotePath = "Fotos"),
            ),
            listenAddress = "192.168.1.50",
            port = 7879,
            readOnly = false, // must stay read-only effectively
            authEnabled = true, // must be rejected/ignored for DLNA
            authUsername = "ignored",
            vfsCachePreset = VfsCachePreset.FULL_BOUNDED,
            dlnaFriendlyName = "Kiwa TV Salón",
            dlnaInterfaceName = "wlan0",
            dlnaAnnounceIntervalSec = 300,
        )

        val params = ServeTargetBuilder.buildServeStartParams(dlnaCfg, null).getOrThrow()
        assertEquals("dlna", params.getString("type"))
        assertEquals("192.168.1.50:7879", params.getString("addr"))
        assertEquals("Kiwa TV Salón", params.getString("name"))
        assertEquals("300s", params.getString("announce_interval"))
        assertEquals("wlan0", params.getJSONArray("interface").getString(0))
        assertEquals("full", params.getString("vfs_cache_mode"))
        assertEquals("512M", params.getString("vfs_cache_max_size"))
        assertTrue(params.getString("fs").startsWith(":combine,upstreams='"))
        // Must NOT send HTTP/WebDAV-only options rejected by rc.CheckParamsUsed in cmd/serve/dlna
        assertFalse(params.has("read_only"))
        assertFalse(params.has("no_seek"))
        assertFalse(params.has("user"))
        assertFalse(params.has("pass"))
        assertFalse(params.has("realm"))
        assertFalse(params.has("server_read_timeout"))
        assertFalse(params.has("max_header_bytes"))

        // Public IP rejected for DLNA
        val publicDlna = dlnaCfg.copy(authEnabled = false, listenAddress = "8.8.8.8")
        val pubRes = ServerValidator.validate(publicDlna, emptyList())
        assertFalse(pubRes.isValid)
        assertTrue(pubRes.errors.any { it.contains("RFC1918") || it.contains("privadas") })

        // Duplicate friendly name warns about upstream rclone MD5 UUID collision
        val validDlna = dlnaCfg.copy(authEnabled = false, readOnly = true)
        val duplicateName = validDlna.copy(id = 11, port = 7880)
        val dupRes = ServerValidator.validate(duplicateName, listOf(validDlna))
        assertTrue(dupRes.isValid)
        assertTrue(dupRes.warnings.any { it.contains("UUID") })
        assertTrue(dupRes.warnings.any { it.contains("red local") })
    }
    @Test
    fun dlna_passesAndroidInterfaceSnapshotToAvoidNetlinkLookups() {
        val config = LocalServerConfig(
            name = "Kiwa TV",
            protocol = ServerProtocol.DLNA,
            remoteName = "media",
            listenAddress = "192.168.1.36",
            port = 7879,
            dlnaInterfaceName = "wlan0",
            dlnaInterfaceIndex = 24,
            dlnaInterfaceMtu = 1500,
            dlnaInterfaceIpv4PrefixLength = 24,
        )
        val params = ServeTargetBuilder.buildServeStartParams(config).getOrThrow()
        assertEquals(24, params.getInt("interface_index"))
        assertEquals(1500, params.getInt("interface_mtu"))
        assertEquals("192.168.1.36", params.getString("interface_ipv4"))
        assertEquals(24, params.getInt("interface_prefix_length"))
    }
}
