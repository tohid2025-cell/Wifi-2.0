package com.example

import android.app.Application
import com.example.usb.AppExitTracker
import com.example.usb.BlocklistManager
import com.example.usb.DomainFilter
import com.example.usb.StandaloneVpnController
import kotlin.concurrent.thread

class UsbSwitcherApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppExitTracker.install(this)
        DomainFilter.initFromPrefs(this)
        StandaloneVpnController.loadPrefs(this)
        thread(name = "blocklist-offline-load", isDaemon = true) {
            runCatching { BlocklistManager.loadCachedOffline(this) }
        }
    }
}
