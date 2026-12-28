package com.example.provider

import com.example.core.serve.LocalServerConfig
import com.example.core.serve.ServerProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SafDocumentIdTest {

    private fun sampleServer(
        id: Long = 42L,
        uuid: String = "550e8400-e29b-41d4-a716-446655440000",
        name: String = "Mi almacenamiento",
        protocol: ServerProtocol = ServerProtocol.WEBDAV,
        username: String = "usuario_secreto",
    ) = LocalServerConfig(
        id = id,
        name = name,
        protocol = protocol,
        remoteName = "crypt_movies",
        remotePath = "Privado",
        listenAddress = "127.0.0.1",
        port = 8080,
        authEnabled = true,
        authUsername = username,
        dlnaUuid = uuid,
    )

    @Test
    fun rootAndDocumentIds_stayStableAcrossRenameAndEdit_andContainNoSecrets() {
        val original = sampleServer()
        val renamedAndEdited = original.copy(
            name = "Películas 4K",
            port = 9091,
            listenAddress = "0.0.0.0",
            remotePath = "Otro",
            authUsername = "otro_usuario",
        )

        val key1 = SafDocumentId.serverKeyFor(original)
        val key2 = SafDocumentId.serverKeyFor(renamedAndEdited)
        assertEquals(key1, key2)
        assertEquals("u_550e8400-e29b-41d4-a716-446655440000", key1)
        assertEquals(SafDocumentId.rootIdFor(original), SafDocumentId.rootIdFor(renamedAndEdited))
        assertEquals(SafDocumentId.encodeRoot(key1), SafDocumentId.encodeRoot(key2))

        val doc1 = SafDocumentId.encode(key1, "Series/Año 2026/Capítulo 01.mkv")
        val doc2 = SafDocumentId.encode(key2, "Series/Año 2026/Capítulo 01.mkv")
        assertEquals(doc1, doc2)

        // Must never leak credentials, host, port, or remote name in IDs
        assertFalse(doc1.contains("usuario_secreto"))
        assertFalse(doc1.contains("127.0.0.1"))
        assertFalse(doc1.contains("8080"))
        assertFalse(doc1.contains("crypt_movies"))
    }

    @Test
    fun deletedServerUuid_neverCollidesWithNewServerReusingSameDbId() {
        val oldServer = sampleServer(id = 7L, uuid = "11111111-1111-4111-8111-111111111111")
        val newServer = sampleServer(id = 7L, uuid = "22222222-2222-4222-8222-222222222222")

        assertFalse(SafDocumentId.rootIdFor(oldServer) == SafDocumentId.rootIdFor(newServer))
        assertFalse(
            SafDocumentId.encode(SafDocumentId.serverKeyFor(oldServer), "a.txt") ==
                SafDocumentId.encode(SafDocumentId.serverKeyFor(newServer), "a.txt"),
        )
    }

    @Test
    fun serverKey_fallsBackToDbIdOnlyWhenUuidMissing() {
        val noUuid = sampleServer(id = 99L, uuid = "")
        assertEquals("i_99", SafDocumentId.serverKeyFor(noUuid))
        assertEquals("r:i_99", SafDocumentId.encodeRoot("i_99"))
    }

    @Test
    fun encodeAndDecode_roundTripSpacesSpecialCharsAndUnicode() {
        val key = "u_550e8400-e29b-41d4-a716-446655440000"
        val paths = listOf(
            "Mi Carpeta/archivo con espacios.pdf",
            "Música/日本語/Canción #1 (100% + Bonus) & más?.flac",
            "Documentos/C++ Guía/informe_añó_ñ_€_🚀.txt",
            "Carpeta/a:b:c=d",
        )
        for (path in paths) {
            val encoded = SafDocumentId.encode(key, path)
            val parsed = SafDocumentId.decode(encoded)
            assertEquals(key, parsed.serverKey)
            assertFalse(parsed.isRoot)
            assertEquals(path, parsed.relativePath)
        }
    }

    @Test
    fun decode_andNormalize_rejectPathTraversalAndMalformedIds() {
        val key = "u_550e8400-e29b-41d4-a716-446655440000"
        val badPaths = listOf(
            "..",
            "../secreto",
            "carpeta/../otro",
            "./archivo",
            "carpeta/./archivo",
            "carpeta\\archivo",
            "carpeta//archivo",
            "mal\u0000nombre",
            "linea\ncontrol",
        )
        for (bad in badPaths) {
            assertThrows("Expected failure for path: $bad", IllegalArgumentException::class.java) {
                SafDocumentId.encode(key, bad)
            }
        }

        val badIds = listOf(
            "",
            "x:$key",
            "r:",
            "r:bad_key",
            "r:$key:extra",
            "p:$key:",
            "p:$key:!!!notbase64!!!",
            "p:$key:${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("../etc/passwd".toByteArray())}",
            "p:$key:${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("/".toByteArray())}",
        )
        for (id in badIds) {
            assertThrows("Expected failure for id: $id", IllegalArgumentException::class.java) {
                SafDocumentId.decode(id)
            }
        }
    }

    @Test
    fun isChildOrSamePath_respectsDirectoryBoundaries() {
        assertTrue(SafDocumentId.isChildOrSamePath("", ""))
        assertTrue(SafDocumentId.isChildOrSamePath("", "a/b/c.txt"))
        assertTrue(SafDocumentId.isChildOrSamePath("Películas", "Películas"))
        assertTrue(SafDocumentId.isChildOrSamePath("Películas", "Películas/Acción/demo.mkv"))
        assertFalse(SafDocumentId.isChildOrSamePath("Películas", "PelículasHD/demo.mkv"))
        assertFalse(SafDocumentId.isChildOrSamePath("Películas/Acción", "Películas/Drama/a.mkv"))
        assertFalse(SafDocumentId.isChildOrSamePath("Películas", "../Películas/a.mkv"))
    }

    @Test
    fun rootDisplayTitle_matchesExpectedFormat() {
        assertEquals(
            "WebDAV — Mi almacenamiento",
            SafDocumentId.rootDisplayTitle(sampleServer(name = "Mi almacenamiento", protocol = ServerProtocol.WEBDAV)),
        )
        assertEquals(
            "HTTP — Películas",
            SafDocumentId.rootDisplayTitle(sampleServer(name = "Películas", protocol = ServerProtocol.HTTP)),
        )
    }
}
