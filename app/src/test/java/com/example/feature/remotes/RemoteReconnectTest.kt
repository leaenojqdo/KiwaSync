package com.example.feature.remotes

import com.example.core.security.LogSanitizer
import com.example.engine.EngineInitConfig
import com.example.engine.EngineStatus
import com.example.engine.FsInfo
import com.example.engine.RcCallResult
import com.example.engine.RcloneEngine
import com.example.engine.RcloneProvider
import com.example.engine.RcloneProviderOption
import com.example.engine.RcloneRcClient
import com.example.engine.RcloneRpcException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private class ScriptedRcloneEngine(
    private val handler: suspend (method: String, inputJson: String) -> RcCallResult,
) : RcloneEngine {
    val calls = mutableListOf<Pair<String, String>>()
    override val status: StateFlow<EngineStatus> = MutableStateFlow(
        EngineStatus.Ready(rcloneVersion = "v1.76.1", hasEnvShim = true, configPath = "/test/rclone.conf"),
    )

    override suspend fun probeAvailability(): EngineStatus = status.value
    override suspend fun initializeOnce(config: EngineInitConfig): EngineStatus = status.value
    override suspend fun callRpc(method: String, inputJson: String): Result<RcCallResult> {
        calls += method to inputJson
        return Result.success(handler(method, inputJson))
    }

    override suspend fun shutdown() {}
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteReconnectTest {

    private fun sampleOAuthProvider(name: String): RcloneProvider = RcloneProvider(
        name = name,
        prefix = name,
        description = "$name backend",
        options = listOf(
            RcloneProviderOption(
                name = "token",
                help = "OAuth Access Token as a JSON blob.",
                defaultStr = "",
                required = false,
                isPassword = true,
                advanced = true,
                type = "string",
                examples = emptyList(),
            ),
        ),
    )

    private fun sampleNonOAuthProvider(name: String): RcloneProvider = RcloneProvider(
        name = name,
        prefix = name,
        description = "$name backend",
        options = listOf(
            RcloneProviderOption(
                name = "host",
                help = "SSH host to connect to.",
                defaultStr = "",
                required = true,
                isPassword = false,
                advanced = false,
                type = "string",
                examples = emptyList(),
            ),
            RcloneProviderOption(
                name = "pass",
                help = "SSH password.",
                defaultStr = "",
                required = false,
                isPassword = true,
                advanced = false,
                type = "string",
                examples = emptyList(),
            ),
        ),
    )

    @Test
    fun reconnect_fullOAuthFlow_preservesOptionsPollsAuthUrlAndVerifies() = runTest {
        val oauthCallbackDone = CompletableDeferred<Unit>()
        val configMap = linkedMapOf(
            "type" to "drive",
            "scope" to "drive.file",
            "root_folder_id" to "folder_abc",
            "chunk_size" to "16M",
            "token" to """{"access_token":"old_tok","refresh_token":"old_ref"}""",
        )
        val logs = mutableListOf<String>()

        val engine = ScriptedRcloneEngine { method, inputJson ->
            val body = if (inputJson.isBlank()) JSONObject() else JSONObject(inputJson)
            when (method) {
                "config/get" -> RcCallResult(200, JSONObject(configMap as Map<*, *>).toString())
                "config/update" -> {
                    assertEquals(0, body.getJSONObject("parameters").length())
                    val opt = body.getJSONObject("opt")
                    assertTrue(opt.getBoolean("nonInteractive"))
                    assertFalse(opt.optBoolean("all", false))
                    when {
                        !opt.optBoolean("continue", false) -> RcCallResult(
                            200,
                            """{"State":"*oauth,teamdrive,,","Option":{"Name":"config_refresh_token","Help":"Token already configured - replace it?","Required":false,"IsPassword":false,"Advanced":false,"Type":"bool","Default":true}}""",
                        )
                        opt.getString("state") == "*oauth,teamdrive,," -> {
                            assertEquals("true", opt.getString("result"))
                            RcCallResult(
                                200,
                                """{"State":"*oauth-islocal,teamdrive,,","Option":{"Name":"config_is_local","Help":"Use web browser to automatically authenticate rclone with remote?","Required":false,"IsPassword":false,"Advanced":false,"Type":"bool","Default":true}}""",
                            )
                        }
                        opt.getString("state") == "*oauth-islocal,teamdrive,," -> {
                            assertEquals("true", opt.getString("result"))
                            oauthCallbackDone.await()
                            configMap["token"] = """{"access_token":"new_tok","refresh_token":"new_ref"}"""
                            RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                        }
                        else -> RcCallResult(500, """{"error":"unexpected state"}""")
                    }
                }
                "config/oauthstatus" -> RcCallResult(
                    200,
                    """{"status":"running","authUrl":"http://127.0.0.1:53682/auth?state=secret_state_xyz"}""",
                )
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { name ->
                RemoteConnectionCheck(
                    healthStatus = RemoteHealthStatus.CONNECTED,
                    statusMessage = "Conexión OK · 4 elementos en raíz · hashes: md5",
                    fsInfo = FsInfo(name, "", listOf("md5"), setOf("About")),
                )
            },
            log = { _, msg -> logs += msg },
            pollIntervalMs = 50L,
            oauthPollTimeoutMs = 2_000L,
        )

        val started = controller.start(
            summary = RemoteSummary(name = "gdrive_work", type = "drive"),
            provider = sampleOAuthProvider("drive"),
        )
        assertTrue(started)
        runCurrent()

        // Step 1: confirm replacing existing token
        assertEquals(ReconnectPhase.AWAITING_ANSWER, controller.state.value.phase)
        assertEquals("config_refresh_token", controller.state.value.pendingOption?.name)
        assertEquals("true", controller.state.value.pendingAnswer)
        controller.submitAnswer()
        runCurrent()

        // Step 2: confirm local OAuth browser auth
        assertEquals(ReconnectPhase.AWAITING_ANSWER, controller.state.value.phase)
        assertEquals("config_is_local", controller.state.value.pendingOption?.name)
        controller.submitAnswer()
        runCurrent()
        advanceTimeBy(60L)
        runCurrent()

        // Real OAuth URL captured via config/oauthstatus
        assertEquals(ReconnectPhase.WAITING_OAUTH_BROWSER, controller.state.value.phase)
        assertEquals(
            "http://127.0.0.1:53682/auth?state=secret_state_xyz",
            controller.state.value.oauthUrl,
        )
        assertEquals(
            "http://127.0.0.1:53682/auth",
            OAuthFlowHelper.sanitizeOAuthDisplayUrl(controller.state.value.oauthUrl!!),
        )
        assertTrue(logs.none { it.contains("secret_state_xyz") })

        // Complete browser callback -> verify -> COMPLETED
        oauthCallbackDone.complete(Unit)
        runCurrent()

        assertEquals(ReconnectPhase.COMPLETED, controller.state.value.phase)
        assertEquals(RemoteHealthStatus.CONNECTED, controller.state.value.healthStatus)
        assertTrue(controller.state.value.configPreserved)
        // Must never delete or recreate the remote
        assertTrue(engine.calls.none { it.first == "config/delete" || it.first == "config/create" })
        // Unrelated options untouched
        assertEquals("drive.file", configMap["scope"])
        assertEquals("folder_abc", configMap["root_folder_id"])
        assertEquals("16M", configMap["chunk_size"])
    }

    @Test
    fun reconnect_manualOAuthFallback_extractsUrlAndSubmitsCode() = runTest {
        val engine = ScriptedRcloneEngine { method, inputJson ->
            val body = if (inputJson.isBlank()) JSONObject() else JSONObject(inputJson)
            when (method) {
                "config/get" -> RcCallResult(200, """{"type":"dropbox","token":"old"}""")
                "config/update" -> {
                    val opt = body.getJSONObject("opt")
                    when {
                        !opt.optBoolean("continue", false) -> RcCallResult(
                            200,
                            """{"State":"*oauth-islocal,,,","Option":{"Name":"config_is_local","Help":"Use web browser?","Required":false,"Type":"bool","Default":true}}""",
                        )
                        opt.getString("state") == "*oauth-islocal,,," -> {
                            assertEquals("false", opt.getString("result"))
                            RcCallResult(
                                200,
                                """{"State":"*oauth-authorize,,,","Option":{"Name":"config_verification_code","Help":"Open https://www.dropbox.com/oauth2/authorize?client_id=abc&response_type=code and paste code here.","Required":true,"Type":"string"}}""",
                            )
                        }
                        opt.getString("state") == "*oauth-authorize,,," -> {
                            assertEquals("user_code_42", opt.getString("result"))
                            RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                        }
                        else -> RcCallResult(500, """{"error":"unexpected"}""")
                    }
                }
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { RemoteConnectionCheck(RemoteHealthStatus.CONNECTED, "Conexión OK") },
            log = { _, _ -> },
        )

        controller.start(RemoteSummary("my_dropbox", "dropbox"), sampleOAuthProvider("dropbox"))
        runCurrent()
        controller.updatePendingAnswer("false")
        controller.submitAnswer()
        runCurrent()

        assertEquals(ReconnectPhase.AWAITING_ANSWER, controller.state.value.phase)
        assertEquals("config_verification_code", controller.state.value.pendingOption?.name)
        assertEquals(
            "https://www.dropbox.com/oauth2/authorize?client_id=abc&response_type=code",
            controller.state.value.oauthUrl,
        )

        controller.updatePendingAnswer("user_code_42")
        controller.submitAnswer()
        runCurrent()

        assertEquals(ReconnectPhase.COMPLETED, controller.state.value.phase)
    }

    @Test
    fun reconnect_cancelStopsActiveOAuthServerAndPreservesConfig() = runTest {
        val neverCompletes = CompletableDeferred<Unit>()
        var stopCalled = false

        val engine = ScriptedRcloneEngine { method, inputJson ->
            val body = if (inputJson.isBlank()) JSONObject() else JSONObject(inputJson)
            when (method) {
                "config/get" -> RcCallResult(200, """{"type":"onedrive","token":"existing"}""")
                "config/update" -> {
                    val opt = body.getJSONObject("opt")
                    if (!opt.optBoolean("continue", false)) {
                        RcCallResult(
                            200,
                            """{"State":"*oauth-islocal,,,","Option":{"Name":"config_is_local","Help":"Use web browser?","Required":false,"Type":"bool","Default":true}}""",
                        )
                    } else {
                        neverCompletes.await()
                        RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                    }
                }
                "config/oauthstatus" -> RcCallResult(
                    200,
                    """{"status":"running","authUrl":"http://127.0.0.1:53682/auth?state=cancel_me"}""",
                )
                "config/oauthstop" -> {
                    stopCalled = true
                    RcCallResult(200, """{}""")
                }
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { error("Should not verify after cancel") },
            log = { _, _ -> },
            pollIntervalMs = 20L,
            oauthPollTimeoutMs = 5_000L,
        )

        controller.start(RemoteSummary("od_personal", "onedrive"), sampleOAuthProvider("onedrive"))
        runCurrent()
        controller.submitAnswer()
        runCurrent()
        advanceTimeBy(30L)
        runCurrent()

        assertEquals(ReconnectPhase.WAITING_OAUTH_BROWSER, controller.state.value.phase)
        controller.cancel()
        runCurrent()

        assertTrue(stopCalled)
        assertEquals(ReconnectPhase.CANCELLED, controller.state.value.phase)
        assertTrue(controller.state.value.configPreserved)
        assertNull(controller.state.value.oauthUrl)
    }

    @Test
    fun reconnect_decliningRefreshTokenKeepsCurrentTokenHonesty() = runTest {
        val engine = ScriptedRcloneEngine { method, inputJson ->
            val body = if (inputJson.isBlank()) JSONObject() else JSONObject(inputJson)
            when (method) {
                "config/get" -> RcCallResult(200, """{"type":"drive","token":"existing"}""")
                "config/update" -> {
                    val opt = body.getJSONObject("opt")
                    if (!opt.optBoolean("continue", false)) {
                        RcCallResult(
                            200,
                            """{"State":"*oauth,,,","Option":{"Name":"config_refresh_token","Help":"Replace token?","Required":false,"Type":"bool","Default":true}}""",
                        )
                    } else {
                        assertEquals("false", opt.getString("result"))
                        RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                    }
                }
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { error("Should not verify when user skipped replacing token") },
            log = { _, _ -> },
        )

        controller.start(RemoteSummary("gdrive", "drive"), sampleOAuthProvider("drive"))
        runCurrent()
        controller.updatePendingAnswer("false")
        controller.submitAnswer()
        runCurrent()

        assertEquals(ReconnectPhase.CANCELLED, controller.state.value.phase)
        assertTrue(controller.state.value.statusMessage.contains("sin cambios"))
    }

    @Test
    fun reconnect_preventsConcurrentRunOnSameRemote() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = ScriptedRcloneEngine { method, _ ->
            when (method) {
                "config/get" -> RcCallResult(200, """{"type":"drive","token":"old"}""")
                "config/update" -> {
                    gate.await()
                    RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                }
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { RemoteConnectionCheck(RemoteHealthStatus.CONNECTED, "OK") },
            log = { _, _ -> },
        )

        assertTrue(controller.start(RemoteSummary("gdrive", "drive"), sampleOAuthProvider("drive")))
        runCurrent()
        assertFalse(controller.start(RemoteSummary("gdrive", "drive"), sampleOAuthProvider("drive")))

        gate.complete(Unit)
        runCurrent()
        assertEquals(ReconnectPhase.COMPLETED, controller.state.value.phase)
    }

    @Test
    fun reconnect_nonOAuthBackendReturnsNotApplicableWithEditHint() = runTest {
        val engine = ScriptedRcloneEngine { method, _ ->
            when (method) {
                "config/get" -> RcCallResult(200, """{"type":"sftp","host":"nas.local","user":"alice"}""")
                "config/update" -> RcCallResult(200, """{"State":"","Option":null,"Error":""}""")
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { error("Should not verify non-OAuth NOT_APPLICABLE") },
            log = { _, _ -> },
        )

        controller.start(RemoteSummary("nas_sftp", "sftp"), sampleNonOAuthProvider("sftp"))
        runCurrent()

        assertEquals(ReconnectPhase.NOT_APPLICABLE, controller.state.value.phase)
        assertNotNull(controller.state.value.nonOAuthHint)
        assertTrue(controller.state.value.nonOAuthHint!!.contains("Editar credenciales"))
    }

    @Test
    fun reconnect_authErrorClassifiesAsAuthExpiredAndKeepsConfig() = runTest {
        val engine = ScriptedRcloneEngine { method, _ ->
            when (method) {
                "config/get" -> RcCallResult(200, """{"type":"drive","token":"old"}""")
                "config/update" -> RcCallResult(
                    500,
                    """{"error":"oauth2: cannot fetch token: 400 Bad Request Response: invalid_grant: Token has been expired or revoked."}""",
                )
                else -> RcCallResult(404, """{"error":"unexpected $method"}""")
            }
        }

        val controller = RemoteReconnectController(
            scope = this,
            rcClient = RcloneRcClient(engine),
            ensureEngineReady = { EngineStatus.Ready("v1.76.1", true, "/test/rclone.conf") },
            verifyRemote = { error("Should not verify on update failure") },
            log = { _, _ -> },
        )

        controller.start(RemoteSummary("gdrive_exp", "drive"), sampleOAuthProvider("drive"))
        runCurrent()

        assertEquals(ReconnectPhase.ERROR, controller.state.value.phase)
        assertEquals(RemoteHealthStatus.AUTH_EXPIRED, controller.state.value.healthStatus)
        assertTrue(controller.state.value.configPreserved)
    }

    @Test
    fun remoteErrorClassifier_distinguishesErrorCategories() {
        assertEquals(
            RemoteHealthStatus.AUTH_EXPIRED,
            RemoteErrorClassifier.classify(
                RcloneRpcException(500, "couldn't list directory: oauth2: token expired or revoked (invalid_grant)"),
            ),
        )
        assertEquals(
            RemoteHealthStatus.AUTH_EXPIRED,
            RemoteErrorClassifier.classify(httpStatus = 401, message = "Unauthorized"),
        )
        assertEquals(
            RemoteHealthStatus.PERMISSION_DENIED,
            RemoteErrorClassifier.classify(httpStatus = 403, message = "insufficientPermissions"),
        )
        assertEquals(
            RemoteHealthStatus.NETWORK_ERROR,
            RemoteErrorClassifier.classify(message = "dial tcp: lookup www.googleapis.com: no such host"),
        )
        assertEquals(
            RemoteHealthStatus.NETWORK_ERROR,
            RemoteErrorClassifier.classify(message = "i/o timeout while connecting to remote"),
        )
        assertEquals(
            RemoteHealthStatus.CONFIG_ERROR,
            RemoteErrorClassifier.classify(message = "didn't find section in config file"),
        )
        assertEquals(
            RemoteHealthStatus.UNAVAILABLE,
            RemoteErrorClassifier.classify(httpStatus = 503, message = "Service Unavailable"),
        )
    }

    @Test
    fun oauthFlowHelper_detectsSupportDynamicallyAndSanitizesDisplayUrl() {
        assertTrue(OAuthFlowHelper.supportsOAuth(sampleOAuthProvider("custom_oauth"), emptySet()))
        assertTrue(OAuthFlowHelper.supportsOAuth(null, setOf("type", "token")))
        assertFalse(OAuthFlowHelper.supportsOAuth(sampleNonOAuthProvider("sftp"), setOf("type", "host")))

        val redacted = OAuthFlowHelper.sanitizeOAuthDisplayUrl(
            "http://127.0.0.1:53682/auth?state=super_secret_state&code=auth_code_999",
        )
        assertEquals("http://127.0.0.1:53682/auth", redacted)
        assertFalse(redacted.contains("super_secret_state"))
        assertFalse(redacted.contains("auth_code_999"))
    }

    @Test
    fun logSanitizer_redactsOAuthStateAndVerificationCodes() {
        val raw = """
            authUrl=http://127.0.0.1:53682/auth?state=s3cr3tState&code=c0de123&authorization_code=az99
            {"config_token":"tok_val","config_verification_code":"ver_999","auth_code":"ac_88"}
            config_verification_code = ini_ver_777
        """.trimIndent()
        val sanitized = LogSanitizer.sanitize(raw)
        assertFalse(sanitized.contains("s3cr3tState"))
        assertFalse(sanitized.contains("c0de123"))
        assertFalse(sanitized.contains("az99"))
        assertFalse(sanitized.contains("tok_val"))
        assertFalse(sanitized.contains("ver_999"))
        assertFalse(sanitized.contains("ac_88"))
        assertFalse(sanitized.contains("ini_ver_777"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }
}
