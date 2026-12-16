package com.example

import android.app.Application
import com.example.core.diagnostics.DeviceDiagnostics
import com.example.core.security.ConfigVault
import com.example.data.preferences.AppPreferencesRepository
import com.example.engine.LibrcloneEngine
import com.example.engine.RcloneEngine

class KiwaSyncContainer(application: Application) {
    val preferencesRepository = AppPreferencesRepository(application)
    val configVault = ConfigVault(application)
    val rcloneEngine: RcloneEngine = LibrcloneEngine()
    val deviceDiagnostics = DeviceDiagnostics(application)
}

class KiwaSyncApplication : Application() {
    lateinit var container: KiwaSyncContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = KiwaSyncContainer(this)
    }
}
