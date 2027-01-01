package com.example.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class PackageInstallerCallbackEvent(
    val sessionId: Int,
    val status: Int,
    val statusMessage: String?,
    val confirmIntent: Intent?,
)

object ApkInstallEventBus {
    private val _events = MutableSharedFlow<PackageInstallerCallbackEvent>(
        replay = 1,
        extraBufferCapacity = 8,
    )
    val events: SharedFlow<PackageInstallerCallbackEvent> = _events.asSharedFlow()

    internal fun publish(event: PackageInstallerCallbackEvent) {
        _events.tryEmit(event)
    }
}

class ApkInstallStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null) return
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE,
        )
        val statusMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val confirmIntent = IntentCompat.getParcelableExtra(
            intent,
            Intent.EXTRA_INTENT,
            Intent::class.java,
        )
        ApkInstallEventBus.publish(
            PackageInstallerCallbackEvent(
                sessionId = sessionId,
                status = status,
                statusMessage = statusMessage,
                confirmIntent = confirmIntent,
            ),
        )
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.example.update.ACTION_INSTALL_STATUS"
    }
}
