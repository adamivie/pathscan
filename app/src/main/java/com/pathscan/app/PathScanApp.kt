package com.pathscan.app

import android.app.Application

/** Holds the scanner so the adapter connection survives screen rotation and activity restarts. */
class PathScanApp : Application() {
    lateinit var controller: ScannerController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = ScannerController(this)
    }
}
