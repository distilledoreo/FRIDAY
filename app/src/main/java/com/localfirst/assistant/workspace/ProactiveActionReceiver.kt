package com.localfirst.assistant.workspace

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.localfirst.assistant.settings.ServerSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Handles one-tap Snooze / Dismiss actions directly from proactive Android notifications. */
class ProactiveActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val nudgeId = intent.getStringExtra(EXTRA_NUDGE_ID)?.takeIf { it.matches(Regex("[a-f0-9]{16,64}")) } ?: return
        val notifId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, 0)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val client = WorkspaceClient(context.applicationContext) { ServerSettingsStore(context.applicationContext).load() }
                when (action) {
                    ACTION_SNOOZE -> client.request("/workspace/agent/proactive/nudges/$nudgeId/snooze", "POST", JSONObject().put("hours", 2))
                    ACTION_DISMISS -> client.request("/workspace/agent/proactive/nudges/$nudgeId/dismiss", "POST")
                }
                if (notifId != 0) {
                    context.getSystemService(NotificationManager::class.java)?.cancel(notifId)
                }
            } catch (_: Exception) {
                // Offline: leave notification intact so the user can retry later.
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_SNOOZE = "com.localfirst.assistant.PROACTIVE_SNOOZE"
        const val ACTION_DISMISS = "com.localfirst.assistant.PROACTIVE_DISMISS"
        const val EXTRA_NUDGE_ID = "nudge_id"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
    }
}
