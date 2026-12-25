package com.example.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

class LibrcloneEngineTest {

    @Test
    fun probeAvailabilityAndInitializeOnce_reportNotBundledWhenAarMissing() = runTest {
        val engine = LibrcloneEngine()
        val probed = engine.probeAvailability()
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
        // Passphrase array must be cleared after initializeOnce returns
        assertTrue(pass.all { it == '\u0000' })

        val rpcResult = engine.callRpc("core/version", "{}")
        assertTrue(rpcResult.isFailure)
    }
}
