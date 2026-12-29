package dev.geckocord

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts GatewayService after device reboot or app update when enabled. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            GatewayService.sync(context)
        }
    }
}
