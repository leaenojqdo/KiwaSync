package com.example.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibrcloneEngineTest {

    private fun isGomobileBundled(): Boolean =
        runCatching { Class.forName(EngineStatus.GOMOBILE_CLASS_NAME) }.isSuccess

    @Test
    fun probeAvailabilityAndBridgeContract_matchActualClasspathState() = runTest {
        val engine = LibrcloneEngine()
        val probed = engine.probeAvailability()

        if (!isGomobileBundled()) {
            assertTrue(probed is EngineStatus.NotBundled)

            val pass = "secret-pass".toCharArray()
            val initialized = engine.initializeOnce(
                EngineInitConfig(
                    configFilePath = "/tmp/rclone.conf",
                    tempDirPath = "/tmp/kiwa_tmp",
                    cacheDirPath = "/tmp/kiwa_cache",
                    configPassphrase = pass,
                ),
            )
            assertTrue(initialized is EngineStatus.NotBundled)
            assertTrue(pass.all { it == '\u0000' })

            val rpcResult = engine.callRpc("core/version", "{}")
            assertTrue(rpcResult.isFailure)
        } else {
            // When librclone.aar IS present (e.g. GitHub Actions CI), verify Kotlin finds
            // org.rclone.gomobile.Gomobile and every required bridge/shim method signature.
            assertTrue(probed is EngineStatus.Uninitialized)
            val clazz = Class.forName(EngineStatus.GOMOBILE_CLASS_NAME)
            assertNotNull(clazz.getMethod("rcloneInitialize"))
            assertNotNull(clazz.getMethod("rcloneRPC", String::class.java, String::class.java))
            assertNotNull(clazz.getMethod("rcloneFinalize"))
            assertNotNull(clazz.getMethod("rcloneSetEnv", String::class.java, String::class.java))
            assertNotNull(clazz.getMethod("rcloneUnsetEnv", String::class.java))
            assertNotNull(clazz.getMethod("rcloneSetConfigPath", String::class.java))
            assertNotNull(clazz.getMethod("rcloneSetConfigPassword", String::class.java))
            assertNotNull(clazz.getMethod("rcloneClearConfigPassword"))
            assertNotNull(clazz.getMethod("rcloneDecryptConfigBytes", ByteArray::class.java, String::class.java))
            assertNotNull(clazz.getMethod("rcloneEncryptConfigBytes", ByteArray::class.java, String::class.java))
            assertNotNull(clazz.getMethod("rcloneValidateConfigBytes", ByteArray::class.java))

            val resultClass = Class.forName("org.rclone.gomobile.RcloneRPCResult")
            assertNotNull(resultClass.getMethod("getStatus"))
            assertNotNull(resultClass.getMethod("getOutput"))
        }
    }
}
