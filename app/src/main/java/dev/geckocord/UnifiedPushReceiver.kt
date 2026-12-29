package dev.geckocord

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject

/**
 * Zero-dependency UnifiedPush connector receiver.
 *
 * Allows users with a UnifiedPush distributor (ntfy, Sunup, NextPush, etc.)
 * to receive closed-app push notifications without keeping GatewayService alive.
 */
class UnifiedPushReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "GeckoCordUP"
        private const val INSTANCE = "geckocord"
        private const val CHANNEL_ID = "messages"
        private const val BASE_NOTIFICATION_ID = 7000

        const val ACTION_NEW_ENDPOINT = "org.unifiedpush.android.connector.NEW_ENDPOINT"
        const val ACTION_MESSAGE = "org.unifiedpush.android.connector.MESSAGE"
        const val ACTION_UNREGISTERED = "org.unifiedpush.android.connector.UNREGISTERED"
        const val ACTION_REGISTRATION_FAILED = "org.unifiedpush.android.connector.REGISTRATION_FAILED"
        private const val ACTION_REGISTER = "org.unifiedpush.android.distributor.REGISTER"
        private const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"

        fun register(context: Context) {
            val intent = Intent(ACTION_REGISTER)
                .putExtra("token", INSTANCE)
                .putExtra("application", context.packageName)
                .putExtra("message", "GeckoCord notifications")
            context.sendBroadcast(intent)
        }

        fun unregister(context: Context) {
            val intent = Intent(ACTION_UNREGISTER)
                .putExtra("token", INSTANCE)
            context.sendBroadcast(intent)
            Prefs(context).unifiedPushEndpoint = ""
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val prefs = Prefs(context)
        when (action) {
            ACTION_NEW_ENDPOINT -> {
                val endpoint = intent.getStringExtra("endpoint").orEmpty()
                prefs.unifiedPushEndpoint = endpoint
                Log.i(TAG, "UnifiedPush endpoint registered")
            }
            ACTION_UNREGISTERED -> {
                prefs.unifiedPushEndpoint = ""
                Log.i(TAG, "UnifiedPush unregistered")
            }
            ACTION_REGISTRATION_FAILED -> {
                prefs.unifiedPushEndpoint = ""
                val reason = intent.getStringExtra("message") ?: "unknown"
                Log.w(TAG, "UnifiedPush registration failed: $reason")
            }
            ACTION_MESSAGE -> {
                val bytes = intent.getByteArrayExtra("bytesMessage")
                val raw = when {
                    bytes != null -> String(bytes, Charsets.UTF_8)
                    else -> intent.getStringExtra("message").orEmpty()
                }
                if (raw.isNotBlank()) showPushNotification(context, raw)
            }
        }
    }

    private fun showPushNotification(context: Context, raw: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val (title, body, deepLink) = parsePayload(raw)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)

        val id = BASE_NOTIFICATION_ID + ("$title:$body".hashCode() and 0x7FFF)
        val openIntent = if (deepLink != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(deepLink), context, MainActivity::class.java)
        } else {
            Intent(context, MainActivity::class.java)
        }.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

        val pi = PendingIntent.getActivity(
            context,
            id,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(id, notification)
    }

    private fun parsePayload(raw: String): Triple<String, String, String?> {
        return try {
            val json = JSONObject(raw)
            val title = json.optString("title").ifBlank { "Discord" }
            val body = json.optString("body").ifBlank { json.optString("message").ifBlank { raw } }
            val channelId = json.optString("channel_id").takeIf { it.isNotBlank() }
            val guildId = json.optString("guild_id").takeIf { it.isNotBlank() && it != "null" }
            val link = when {
                channelId != null && guildId != null -> "https://discord.com/channels/$guildId/$channelId"
                channelId != null -> "https://discord.com/channels/@me/$channelId"
                else -> null
            }
            Triple(title, body, link)
        } catch (_: Exception) {
            Triple("Discord", raw, null)
        }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Discord messages",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifications for Discord DMs and mentions"
            }
        )
    }
}
