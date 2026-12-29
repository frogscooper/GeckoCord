package dev.geckocord

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder

/**
 * Keeps GeckoCord alive as a microphone foreground service while connected to
 * a Discord voice channel, manages communication audio focus & Bluetooth/headset/speaker
 * routing, and exposes Mute / Deafen / Audio Route / Stop notification controls.
 */
class VoiceService : Service() {
    companion object {
        private const val CHANNEL_ID = "voice_call"
        private const val NOTIFICATION_ID = 4201
        private const val ACTION_STOP = "dev.geckocord.VOICE_STOP"
        private const val ACTION_MUTE = "dev.geckocord.VOICE_MUTE"
        private const val ACTION_DEAFEN = "dev.geckocord.VOICE_DEAFEN"
        private const val ACTION_CYCLE_AUDIO = "dev.geckocord.VOICE_AUDIO_ROUTE"

        const val EXTRA_DISCONNECT_VOICE = "dev.geckocord.DISCONNECT_VOICE"
        const val EXTRA_VOICE_ACTION = "dev.geckocord.VOICE_ACTION"
        const val VOICE_ACTION_MUTE = "mute"
        const val VOICE_ACTION_DEAFEN = "deafen"
        private const val EXTRA_MUTED = "muted"
        private const val EXTRA_DEAFENED = "deafened"

        fun start(context: Context, muted: Boolean = false, deafened: Boolean = false) {
            val intent = Intent(context, VoiceService::class.java)
                .putExtra(EXTRA_MUTED, muted)
                .putExtra(EXTRA_DEAFENED, deafened)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceService::class.java))
        }
    }

    private lateinit var audioManager: AudioManager
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var focusRequest: AudioFocusRequest? = null
    private var audioConfigured = false
    private var speakerOn = false
    private var routeLabel = "Earpiece"
    private var routeIndex = 0
    private var muted = false
    private var deafened = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(EXTRA_DISCONNECT_VOICE, true)
                )
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_MUTE -> {
                sendVoiceAction(VOICE_ACTION_MUTE)
                muted = !muted
                refreshNotification()
                return START_NOT_STICKY
            }
            ACTION_DEAFEN -> {
                sendVoiceAction(VOICE_ACTION_DEAFEN)
                deafened = !deafened
                if (deafened) muted = true
                refreshNotification()
                return START_NOT_STICKY
            }
            ACTION_CYCLE_AUDIO -> {
                cycleAudioRoute()
                refreshNotification()
                return START_NOT_STICKY
            }
        }

        if (intent != null) {
            if (intent.hasExtra(EXTRA_MUTED)) muted = intent.getBooleanExtra(EXTRA_MUTED, muted)
            if (intent.hasExtra(EXTRA_DEAFENED)) deafened = intent.getBooleanExtra(EXTRA_DEAFENED, deafened)
        }
        acquireCommunicationAudio()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        return START_NOT_STICKY
    }

    private fun sendVoiceAction(action: String) {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_VOICE_ACTION, action)
        )
    }

    @Suppress("DEPRECATION")
    private fun acquireCommunicationAudio() {
        if (audioConfigured) return
        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .build()
            audioManager.requestAudioFocus(req)
            focusRequest = req
        } else {
            audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
        // Prefer an already-connected Bluetooth or wired headset by default.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val preferred = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (preferred != null && audioManager.setCommunicationDevice(preferred)) {
                routeLabel = deviceLabel(preferred.type)
                speakerOn = false
            }
        }
        audioConfigured = true
    }

    @Suppress("DEPRECATION")
    private fun cycleAudioRoute() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices.filter {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE ||
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
            if (devices.isEmpty()) return
            routeIndex = (routeIndex + 1) % devices.size
            val next = devices[routeIndex]
            if (next.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
                audioManager.clearCommunicationDevice()
                speakerOn = false
            } else {
                audioManager.setCommunicationDevice(next)
                speakerOn = next.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            routeLabel = deviceLabel(next.type)
        } else {
            speakerOn = !speakerOn
            audioManager.isSpeakerphoneOn = speakerOn
            routeLabel = if (speakerOn) "Speaker" else "Earpiece"
        }
    }

    private fun deviceLabel(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> "Headset"
        else -> "Earpiece"
    }

    @Suppress("DEPRECATION")
    private fun releaseCommunicationAudio() {
        if (!audioConfigured) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            audioManager.isSpeakerphoneOn = false
        }
        audioManager.mode = previousAudioMode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            audioManager.abandonAudioFocus(null)
        }
        audioConfigured = false
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Voice calls",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shown while connected to a Discord voice channel"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun serviceActionIntent(requestCode: Int, action: String): PendingIntent =
        PendingIntent.getService(
            this,
            requestCode,
            Intent(this, VoiceService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val statusParts = mutableListOf<String>()
        if (deafened) statusParts += "Deafened"
        else if (muted) statusParts += "Muted"
        statusParts += routeLabel
        val statusText = statusParts.joinToString(" • ")

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("GeckoCord voice connected")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (muted) "Unmute" else "Mute",
                    serviceActionIntent(2, ACTION_MUTE)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (deafened) "Undeafen" else "Deafen",
                    serviceActionIntent(4, ACTION_DEAFEN)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    routeLabel,
                    serviceActionIntent(3, ACTION_CYCLE_AUDIO)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Stop",
                    serviceActionIntent(1, ACTION_STOP)
                ).build()
            )
            .build()
    }

    override fun onDestroy() {
        releaseCommunicationAudio()
        super.onDestroy()
    }
}
