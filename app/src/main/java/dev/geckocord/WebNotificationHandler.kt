package dev.geckocord

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.mozilla.geckoview.WebNotification
import org.mozilla.geckoview.WebNotificationDelegate
import java.util.concurrent.ConcurrentHashMap

/**
 * Bridges GeckoView in-session Web Notifications to Android notifications,
 * forwarding tap and swipe-dismiss events back to Discord web.
 */
class WebNotificationHandler(context: Context) : WebNotificationDelegate {
    companion object {
        private const val CHANNEL_ID = "messages"
        private const val BASE_NOTIFICATION_ID = 5000
        const val EXTRA_WEB_NOTIFICATION_ID = "dev.geckocord.WEB_NOTIFICATION_ID"
        const val EXTRA_WEB_NOTIFICATION_DISMISS = "dev.geckocord.WEB_NOTIFICATION_DISMISS"
        const val EXTRA_WEB_NOTIFICATION_URL = "dev.geckocord.WEB_NOTIFICATION_URL"
    }

    private val appContext = context.applicationContext
    private val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val active = ConcurrentHashMap<Int, WebNotification>()

    init {
        ensureChannel()
    }

    override fun onShowNotification(notification: WebNotification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            appContext.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notification.dismiss()
            return
        }
        val id = notificationId(notification)
        active[id] = notification
        val openIntent = PendingIntent.getActivity(
            appContext,
            id,
            Intent(appContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_WEB_NOTIFICATION_ID, id)
                .putExtra(EXTRA_WEB_NOTIFICATION_URL, notification.source),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val dismissIntent = PendingIntent.getActivity(
            appContext,
            id + 100_000,
            Intent(appContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_WEB_NOTIFICATION_DISMISS, id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(appContext, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(appContext)
        }
        val androidNotification = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(notification.title?.takeIf { it.isNotBlank() } ?: "Discord")
            .setContentText(notification.text ?: "")
            .setAutoCancel(true)
            .setOnlyAlertOnce(notification.silent)
            .setContentIntent(openIntent)
            .setDeleteIntent(dismissIntent)
            .build()
        nm.notify(id, androidNotification)
    }

    override fun onCloseNotification(notification: WebNotification) {
        val id = notificationId(notification)
        active.remove(id)
        nm.cancel(id)
    }

    fun handleClick(id: Int): Boolean {
        val notification = active.remove(id) ?: return false
        notification.click()
        return true
    }

    fun handleDismiss(id: Int) {
        active.remove(id)?.dismiss()
    }

    private fun notificationId(notification: WebNotification): Int {
        val key = notification.tag.takeIf { it.isNotBlank() } ?: "${notification.title}:${notification.text}"
        return BASE_NOTIFICATION_ID + (key.hashCode() and 0x7FFF)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Discord messages",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Live notifications from Discord web while GeckoCord is running"
        }
        nm.createNotificationChannel(channel)
    }
}
