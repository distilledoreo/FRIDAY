package com.localfirst.assistant.voice

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.localfirst.assistant.phone.PermissionBroker
import com.localfirst.assistant.settings.ServerSettingsStore

/** Restarts the opt-in "Hey FRIDAY" wake-word service after device reboot when enabled. */
class WakeWordBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val settings = runCatching { ServerSettingsStore(context.applicationContext).load() }.getOrNull() ?: return
        if (settings.wakeWord && PermissionBroker.isGranted(context, Manifest.permission.RECORD_AUDIO)) {
            runCatching { WakeWordService.start(context.applicationContext) }
        }
    }
}
