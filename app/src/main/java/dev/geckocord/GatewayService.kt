package dev.geckocord

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.random.Random

/**
 * Lightweight background Discord Gateway v10 WebSocket client that delivers
 * closed-app message notifications without FCM or a third-party push server.
 *
 * Opt-in only: requires a user-supplied Discord token in GeckoCord Settings.
 * Tokens are never logged.
 */
class GatewayService : Service() {
    companion object {
        private const val TAG = "GeckoCordGateway"
        private const val DEFAULT_GATEWAY_URL = "wss://gateway.discord.gg/?v=10&encoding=json"
        private const val STATUS_CHANNEL_ID = "gateway_status"
        private const val MSG_CHANNEL_ID = "messages"
        private const val STATUS_NOTIFICATION_ID = 4301
        private const val BASE_MSG_NOTIFICATION_ID = 6000
        private const val ACTION_STOP = "dev.geckocord.GATEWAY_STOP"

        private const val OP_DISPATCH = 0
        private const val OP_HEARTBEAT = 1
        private const val OP_IDENTIFY = 2
        private const val OP_RESUME = 6
        private const val OP_RECONNECT = 7
        private const val OP_INVALID_SESSION = 9
        private const val OP_HELLO = 10
        private const val OP_HEARTBEAT_ACK = 11

        private const val CLOSE_AUTH_FAILED = 4004
        private const val CLOSE_INVALID_INTENTS = 4013
        private const val CLOSE_DISALLOWED_INTENTS = 4014

        fun sync(context: Context) {
            val prefs = Prefs(context)
            if (prefs.pushEnabled && prefs.gatewayToken.isNotBlank()) {
                start(context)
            } else {
                stop(context)
            }
        }

        fun start(context: Context) {
            val intent = Intent(context, GatewayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, GatewayService::class.java))
        }
    }

    private lateinit var prefs: Prefs
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    private var destroyed = false
    private var reconnectAttempt = 0
    private var heartbeatIntervalMs = 0L
    private var lastSeq: Int? = null
    private var sessionId: String? = null
    private var resumeUrl: String? = null
    private var selfUserId: String? = null
    private var awaitingAck = false

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (destroyed || socket == null) return
            if (awaitingAck) {
                Log.w(TAG, "Missed heartbeat ACK; reconnecting")
                socket?.cancel()
                return
            }
            sendHeartbeat()
            awaitingAck = true
            mainHandler.postDelayed(this, heartbeatIntervalMs)
        }
    }

    private val reconnectRunnable = Runnable {
        if (!destroyed) connect()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        ensureChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            prefs.pushEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }
        val token = prefs.gatewayToken.trim()
        if (!prefs.pushEnabled || token.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundStatus("Connecting to Discord…")
        if (socket == null) connect()
        return START_STICKY
    }

    private fun connect() {
        if (destroyed) return
        val token = prefs.gatewayToken.trim()
        if (!prefs.pushEnabled || token.isEmpty()) {
            stopSelf()
            return
        }
        val baseUrl = resumeUrl ?: DEFAULT_GATEWAY_URL
        val url = if (baseUrl.contains("?")) baseUrl else "$baseUrl/?v=10&encoding=json"
        val req = Request.Builder().url(url).build()
        awaitingAck = false
        socket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                handlePayload(webSocket, text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onSocketLost(code)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Gateway failure: ${t.message}")
                onSocketLost(response?.code ?: 0)
            }
        })
    }

    private fun handlePayload(ws: WebSocket, text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        if (!json.isNull("s")) lastSeq = json.optInt("s")

        when (json.optInt("op", -1)) {
            OP_HELLO -> {
                val d = json.optJSONObject("d") ?: return
                heartbeatIntervalMs = d.optLong("heartbeat_interval", 41_250L)
                startHeartbeat()
                val sid = sessionId
                val seq = lastSeq
                if (sid != null && seq != null) {
                    sendResume(ws, sid, seq)
                } else {
                    sendIdentify(ws)
                }
            }
            OP_HEARTBEAT -> sendHeartbeat()
            OP_HEARTBEAT_ACK -> awaitingAck = false
            OP_RECONNECT -> {
                ws.close(4000, "Reconnect requested")
            }
            OP_INVALID_SESSION -> {
                val resumable = json.optBoolean("d", false)
                if (!resumable) {
                    sessionId = null
                    lastSeq = null
                    resumeUrl = null
                }
                ws.close(4000, "Invalid session")
            }
            OP_DISPATCH -> handleDispatch(json.optString("t"), json.optJSONObject("d"))
        }
    }

    private fun handleDispatch(event: String, data: JSONObject?) {
        data ?: return
        when (event) {
            "READY" -> {
                reconnectAttempt = 0
                sessionId = data.optString("session_id").takeIf { it.isNotBlank() }
                resumeUrl = data.optString("resume_gateway_url").takeIf { it.isNotBlank() }
                selfUserId = data.optJSONObject("user")?.optString("id")
                updateStatus("Listening for notifications")
                Log.i(TAG, "Gateway READY")
            }
            "RESUMED" -> {
                reconnectAttempt = 0
                updateStatus("Listening for notifications")
                Log.i(TAG, "Gateway RESUMED")
            }
            "MESSAGE_CREATE" -> maybeNotifyMessage(data)
        }
    }

    private fun maybeNotifyMessage(msg: JSONObject) {
        val author = msg.optJSONObject("author") ?: return
        val authorId = author.optString("id")
        if (authorId.isNotEmpty() && authorId == selfUserId) return

        val guildId = msg.optString("guild_id").takeIf { it.isNotBlank() && it != "null" }
        val isDm = guildId == null
        val mentionsEveryone = msg.optBoolean("mention_everyone", false)
        val mentionsMe = containsUserId(msg.optJSONArray("mentions"), selfUserId)
        val repliesToMe = msg.optJSONObject("referenced_message")
            ?.optJSONObject("author")
            ?.optString("id") == selfUserId

        val shouldNotify = !prefs.notifyMentionsOnly || isDm || mentionsEveryone || mentionsMe || repliesToMe
        if (!shouldNotify) return

        val sender = author.optString("global_name").takeIf { it.isNotBlank() && it != "null" }
            ?: author.optString("username").ifBlank { "Discord" }
        val content = msg.optString("content").ifBlank {
            if ((msg.optJSONArray("attachments")?.length() ?: 0) > 0) "Sent an attachment" else "New message"
        }
        val channelId = msg.optString("channel_id")
        val targetUrl = if (isDm) {
            "https://discord.com/channels/@me/$channelId"
        } else {
            "https://discord.com/channels/$guildId/$channelId"
        }
        postMessageNotification(channelId, sender, content, targetUrl)
    }

    private fun containsUserId(mentions: JSONArray?, userId: String?): Boolean {
        if (mentions == null || userId.isNullOrEmpty()) return false
        for (i in 0 until mentions.length()) {
            if (mentions.optJSONObject(i)?.optString("id") == userId) return true
        }
        return false
    }

    private fun postMessageNotification(channelId: String, title: String, text: String, deepLink: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val id = BASE_MSG_NOTIFICATION_ID + (channelId.hashCode() and 0x7FFF)
        val openIntent = PendingIntent.getActivity(
            this,
            id,
            Intent(Intent.ACTION_VIEW, Uri.parse(deepLink), this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, MSG_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        nm.notify(id, notification)
    }

    private fun sendIdentify(ws: WebSocket) {
        val token = prefs.gatewayToken.trim()
        val payload = JSONObject()
            .put("op", OP_IDENTIFY)
            .put(
                "d",
                JSONObject()
                    .put("token", token)
                    .put("capabilities", 16381)
                    .put(
                        "properties",
                        JSONObject()
                            .put("os", "Linux")
                            .put("browser", "Firefox")
                            .put("device", "")
                    )
                    .put("compress", false)
            )
        ws.send(payload.toString())
    }

    private fun sendResume(ws: WebSocket, sid: String, seq: Int) {
        val payload = JSONObject()
            .put("op", OP_RESUME)
            .put(
                "d",
                JSONObject()
                    .put("token", prefs.gatewayToken.trim())
                    .put("session_id", sid)
                    .put("seq", seq)
            )
        ws.send(payload.toString())
    }

    private fun sendHeartbeat() {
        val d: Any = lastSeq ?: JSONObject.NULL
        socket?.send(JSONObject().put("op", OP_HEARTBEAT).put("d", d).toString())
    }

    private fun startHeartbeat() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        val jitter = (heartbeatIntervalMs * Random.nextDouble(0.1, 0.9)).toLong()
        mainHandler.postDelayed(heartbeatRunnable, jitter)
    }

    private fun onSocketLost(code: Int) {
        mainHandler.removeCallbacks(heartbeatRunnable)
        socket = null
        if (destroyed) return
        if (code == CLOSE_AUTH_FAILED || code == CLOSE_INVALID_INTENTS || code == CLOSE_DISALLOWED_INTENTS) {
            Log.w(TAG, "Permanent gateway close ($code); disabling background push")
            updateStatus("Authentication failed ($code)")
            prefs.pushEnabled = false
            stopSelf()
            return
        }
        reconnectAttempt++
        val delayMs = min(60_000L, 1_000L * (1L shl min(reconnectAttempt, 6)))
        updateStatus("Reconnecting in ${delayMs / 1000}s…")
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun startForegroundStatus(text: String) {
        val notification = buildStatusNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                STATUS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            )
        } else {
            startForeground(STATUS_NOTIFICATION_ID, notification)
        }
    }

    private fun updateStatus(text: String) {
        if (destroyed) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(STATUS_NOTIFICATION_ID, buildStatusNotification(text))
    }

    private fun buildStatusNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, GatewayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, STATUS_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("GeckoCord background notifications")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Disable", stopIntent).build())
            .build()
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(STATUS_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    STATUS_CHANNEL_ID,
                    "Background connection",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "Keeps the Discord Gateway connection open for closed-app notifications"
                    setShowBadge(false)
                }
            )
        }
        if (nm.getNotificationChannel(MSG_CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    MSG_CHANNEL_ID,
                    "Discord messages",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Notifications for Discord DMs and mentions"
                }
            )
        }
    }

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.removeCallbacks(reconnectRunnable)
        socket?.close(1000, "Service stopped")
        socket = null
        client.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
}
