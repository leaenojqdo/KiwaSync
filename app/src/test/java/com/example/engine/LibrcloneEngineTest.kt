package com.example.engine

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertTrue
import org.junit.Test

class LibrcloneEngineTest {

    @Test
    fun probeAvailability_reportsNotBundledWhenAarMissing() = runTest {
        val engine = LibrcloneEngine()
        val status = engine.probeAvailability()
        assertTrue(status is EngineStatus.NotBundled)

        val rpcResult = engine.callRpc("core/version", "{}")
        assertTrue(rpcResult.isFailure)
    }
}
