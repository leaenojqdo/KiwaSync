package com.example.engine

import com.example.core.transfer.LocalDigestSnapshot
import com.example.core.transfer.VerificationEngine
import com.example.core.transfer.VerificationOutcome
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Test-only fake engine used strictly inside src/test to validate RC JSON parsing
 * and VerificationEngine failure/success branches without simulating data in production code.
 */
private class FakeRcloneEngine(
    private val handler: (method: String, inputJson: String) -> RcCallResult,
) : RcloneEngine {
    override val status: StateFlow<EngineStatus> = MutableStateFlow(
        EngineStatus.Ready(rcloneVersion = "v1.76.1", hasEnvShim = true, configPath = "/test/rclone.conf"),
    )

    override suspend fun probeAvailability(): EngineStatus = status.value
    override suspend fun initializeOnce(config: EngineInitConfig): EngineStatus = status.value
    override suspend fun callRpc(method: String, inputJson: String): Result<RcCallResult> =
        Result.success(handler(method, inputJson))

    override suspend fun shutdown() {}
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RcloneRcAndVerificationTest {

    @Test
    fun rcClient_parsesVersionProvidersRemotesWizardAndErrors() = runTest {
        val fake = FakeRcloneEngine { method, _ ->
            when (method) {
                "core/version" -> RcCallResult(
                    200,
                    """{"version":"v1.76.1","os":"android","arch":"arm64","goVersion":"go1.25.0"}""",
                )
                "config/providers" -> RcCallResult(
                    200,
                    """{"providers":[{"Name":"s3","Prefix":"s3","Description":"Amazon S3","Options":[{"Name":"provider","Help":"Choose provider","Required":true,"IsPassword":false,"Advanced":false,"Type":"string","Examples":[{"Value":"AWS","Help":"Amazon Web Services"}]}]}]}""",
                )
                "config/listremotes" -> RcCallResult(200, """{"remotes":["z_nas","a_drive"]}""")
                "config/create" -> RcCallResult(
                    200,
                    """{"State":"step_token","Option":{"Name":"config_token","Help":"OAuth token","Required":true,"IsPassword":false,"Advanced":false,"Type":"string"},"Error":""}""",
                )
                "operations/about" -> RcCallResult(500, """{"error":"secret=super_leak not supported"}""")
                else -> RcCallResult(404, """{"error":"unknown method $method"}""")
            }
        }
        val client = RcloneRcClient(fake)

        val version = client.getVersion().getOrThrow()
        assertEquals("v1.76.1", version.version)
        assertEquals("arm64", version.arch)

        val providers = client.listProviders().getOrThrow()
        assertEquals(1, providers.size)
        assertEquals("s3", providers.first().name)
        assertEquals("AWS", providers.first().options.first().examples.first().first)

        val remotes = client.listRemotes().getOrThrow()
        assertEquals(listOf("a_drive", "z_nas"), remotes)

        val wizard = client.createRemote("my_drive", "drive", emptyMap()).getOrThrow()
        assertEquals("step_token", wizard.state)
        assertEquals("config_token", wizard.option?.name)

        val aboutErr = client.about("my_drive:")
        assertTrue(aboutErr.isFailure)
        assertTrue(aboutErr.exceptionOrNull() is RcloneRpcException)
    }

    @Test
    fun verificationEngine_enforcesSourceUnchangedSizeHashAndFallbackSpaceGuard() = runTest {
        val snapshot = LocalDigestSnapshot(
            sizeBytes = 1024L,
            lastModified = 1_700_000_000L,
            sha256Hex = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            md5Hex = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
            sha1Hex = null,
        )

        // 1. Source modified -> MUST fail before deleting
        val unchangedCheck = VerificationEngine(
            RcloneRcClient(FakeRcloneEngine { _, _ -> error("Should not call RPC when source changed") }),
        ).verifyRemoteObject(
            remoteFs = "cloud:",
            remotePath = "dir/file.bin",
            originalSnapshot = snapshot,
            currentSourceSize = 2048L,
            currentSourceLastModified = snapshot.lastModified,
            fallbackTempDir = null,
            availableTempBytes = 0L,
        )
        assertTrue(unchangedCheck is VerificationOutcome.Failed)

        // 2. Exact size + matching SHA-256 -> Verified
        val matchedHash = VerificationEngine(
            RcloneRcClient(
                FakeRcloneEngine { _, _ ->
                    RcCallResult(
                        200,
                        """{"item":{"Path":"dir/file.bin","Name":"file.bin","Size":1024,"IsDir":false,"Hashes":{"sha256":"${snapshot.sha256Hex}"}}}""",
                    )
                },
            ),
        ).verifyRemoteObject(
            remoteFs = "cloud:",
            remotePath = "dir/file.bin",
            originalSnapshot = snapshot,
            currentSourceSize = 1024L,
            currentSourceLastModified = snapshot.lastModified,
            fallbackTempDir = null,
            availableTempBytes = 0L,
        )
        assertTrue(matchedHash is VerificationOutcome.Verified)
        assertEquals("SIZE+HASH_SHA256", (matchedHash as VerificationOutcome.Verified).method)

        // 3. Size mismatch -> Failed
        val badSize = VerificationEngine(
            RcloneRcClient(
                FakeRcloneEngine { _, _ ->
                    RcCallResult(200, """{"item":{"Path":"dir/file.bin","Name":"file.bin","Size":900,"IsDir":false}}""")
                },
            ),
        ).verifyRemoteObject(
            remoteFs = "cloud:",
            remotePath = "dir/file.bin",
            originalSnapshot = snapshot,
            currentSourceSize = 1024L,
            currentSourceLastModified = snapshot.lastModified,
            fallbackTempDir = null,
            availableTempBytes = 0L,
        )
        assertTrue(badSize is VerificationOutcome.Failed)

        // 4. Hash mismatch -> Failed
        val badHash = VerificationEngine(
            RcloneRcClient(
                FakeRcloneEngine { _, _ ->
                    RcCallResult(
                        200,
                        """{"item":{"Path":"dir/file.bin","Name":"file.bin","Size":1024,"IsDir":false,"Hashes":{"sha256":"cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"}}}""",
                    )
                },
            ),
        ).verifyRemoteObject(
            remoteFs = "cloud:",
            remotePath = "dir/file.bin",
            originalSnapshot = snapshot,
            currentSourceSize = 1024L,
            currentSourceLastModified = snapshot.lastModified,
            fallbackTempDir = null,
            availableTempBytes = 0L,
        )
        assertTrue(badHash is VerificationOutcome.Failed)

        // 5. No remote hashes + insufficient temp space for readback fallback -> Failed
        val tmpDir = Files.createTempDirectory("kiwa_verify_test").toFile()
        try {
            val noSpace = VerificationEngine(
                RcloneRcClient(
                    FakeRcloneEngine { _, _ ->
                        RcCallResult(200, """{"item":{"Path":"dir/file.bin","Name":"file.bin","Size":1024,"IsDir":false,"Hashes":{}}}""")
                    },
                ),
            ).verifyRemoteObject(
                remoteFs = "cloud:",
                remotePath = "dir/file.bin",
                originalSnapshot = snapshot,
                currentSourceSize = 1024L,
                currentSourceLastModified = snapshot.lastModified,
                fallbackTempDir = tmpDir,
                availableTempBytes = 500L,
            )
            assertTrue(noSpace is VerificationOutcome.Failed)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun rcClient_detectsRemotesAfterReloadAndTestsConnectivity() = runTest {
        val fake = FakeRcloneEngine { method, _ ->
            when (method) {
                "config/listremotes" -> RcCallResult(200, """{"remotes":["gdrive_personal","nas_local"]}""")
                "config/dump" -> RcCallResult(
                    200,
                    """{"gdrive_personal":{"type":"drive"},"nas_local":{"type":"sftp"}}""",
                )
                "operations/fsinfo" -> RcCallResult(
                    200,
                    """{"Name":"gdrive_personal","Root":"","Hashes":["md5"],"Features":{"About":true}}""",
                )
                "operations/list" -> RcCallResult(
                    200,
                    """{"list":[{"Path":"Fotos","Name":"Fotos","Size":0,"MimeType":"inode/directory","ModTime":"","IsDir":true}]}""",
                )
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }
        val client = RcloneRcClient(fake)
        val remotes = client.listRemotes().getOrThrow()
        val dump = client.dumpConfig().getOrThrow()
        assertEquals(listOf("gdrive_personal", "nas_local"), remotes)
        assertEquals("drive", dump["gdrive_personal"]?.get("type"))
        assertEquals("sftp", dump["nas_local"]?.get("type"))

        val info = client.fsInfo("gdrive_personal").getOrThrow()
        val rootEntries = client.list("gdrive_personal", "", recursive = false, showHash = false).getOrThrow()
        assertEquals(listOf("md5"), info.hashes)
        assertEquals(1, rootEntries.size)
        assertEquals("Fotos", rootEntries.first().name)
    }

    @Test
    fun rcClient_sendsContinuationInsideOptAndHandlesOAuthEndpoints() = runTest {
        val capturedCalls = mutableListOf<Pair<String, String>>()
        val fake = FakeRcloneEngine { method, inputJson ->
            capturedCalls += method to inputJson
            when (method) {
                "config/update" -> RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                "config/create" -> RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                "config/oauthstatus" -> RcCallResult(
                    200,
                    """{"status":"running","authUrl":"http://127.0.0.1:53682/auth?state=opaque_state"}""",
                )
                "config/oauthstop" -> RcCallResult(200, """{}""")
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }
        val client = RcloneRcClient(fake)

        client.updateRemote(
            name = "gdrive",
            parameters = emptyMap(),
            nonInteractive = true,
            all = false,
            state = "*oauth-islocal,teamdrive,,",
            result = "true",
        ).getOrThrow()

        val updateBody = org.json.JSONObject(capturedCalls.first { it.first == "config/update" }.second)
        assertTrue(!updateBody.has("state"))
        assertTrue(!updateBody.has("result"))
        val updateOpt = updateBody.getJSONObject("opt")
        assertEquals(true, updateOpt.getBoolean("nonInteractive"))
        assertEquals(true, updateOpt.getBoolean("continue"))
        assertEquals("*oauth-islocal,teamdrive,,", updateOpt.getString("state"))
        assertEquals("true", updateOpt.getString("result"))
        assertTrue(!updateOpt.has("all"))

        client.createRemote(
            name = "dropbox_new",
            type = "dropbox",
            parameters = emptyMap(),
            nonInteractive = true,
            state = "*oauth,,,",
            result = "true",
        ).getOrThrow()
        val createBody = org.json.JSONObject(capturedCalls.first { it.first == "config/create" }.second)
        assertTrue(!createBody.has("state"))
        assertTrue(!createBody.has("result"))
        val createOpt = createBody.getJSONObject("opt")
        assertEquals(true, createOpt.getBoolean("continue"))
        assertEquals("*oauth,,,", createOpt.getString("state"))
        assertEquals("true", createOpt.getString("result"))

        val status = client.getOAuthStatus().getOrThrow()
        assertTrue(status.running)
        assertEquals("running", status.status)
        assertEquals("http://127.0.0.1:53682/auth?state=opaque_state", status.authUrl)

        assertTrue(client.stopOAuth().isSuccess)
    }
}
