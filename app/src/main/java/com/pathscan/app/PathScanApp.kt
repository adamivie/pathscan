package com.pathscan.app

import android.app.Application

/** Holds the scanner and settings so they survive screen rotation and activity restarts. */
class PathScanApp : Application() {
    lateinit var controller: ScannerController
        private set
    lateinit var settings: SettingsStore
        private set

    override fun onCreate() {
        super.onCreate()
        settings = SettingsStore(this)
        controller = ScannerController(this, settings)
    }
}
