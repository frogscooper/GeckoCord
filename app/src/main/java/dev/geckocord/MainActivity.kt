package dev.geckocord

import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.util.Rational
import android.webkit.MimeTypeMap
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import org.json.JSONObject
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebResponse

/** Embeds Discord web in GeckoView instead of Chromium WebView. */
class MainActivity : Activity() {
    companion object {
        private const val TAG = "GeckoCord"
        private const val EVAL_TAG = "GeckoCordEval"
        private const val EVAL_ACTION = "dev.geckocord.EVAL"
        private var runtime: GeckoRuntime? = null
        private const val DISCORD_URL = "https://discord.com/app"

        // Discord's mobile-UA site only nags you to install the app, so we ask for
        // the desktop client and make it phone-friendly with the built-in
        // "mobile" extension (assets/mobile/).
        private const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64; rv:162.0) Gecko/20100101 Firefox/162.0"

        private const val MOBILE_EXT_URI = "resource://android/assets/mobile/"
        private const val MOBILE_EXT_ID = "mobile@geckocord"
        private const val NATIVE_APP = "geckocord"
        private const val BACK_TIMEOUT_MS = 300L
        private const val REQ_PERMISSIONS = 1001
        private const val REQ_FILE_PICKER = 1002
        private const val REQ_SETTINGS = 1003
        private const val KEY_LAST_URL = "last_url"
        private const val MAX_CRASH_RELOADS = 3
        private const val CRASH_WINDOW_MS = 30_000L
        private val DISCORD_DARK = Color.rgb(0x1E, 0x1F, 0x22)
        private val CSS_RGB = Regex("""rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)""")
    }

    private lateinit var prefs: Prefs
    private lateinit var session: GeckoSession
    private lateinit var geckoView: GeckoView
    private val handler = Handler(Looper.getMainLooper())

    private var port: WebExtension.Port? = null
    private var canGoBack = false
    private var pageCanHandleBack = false
    private var backCallback: OnBackInvokedCallback? = null
    private var backCallbackRegistered = false
    private var backId = 0
    private var pendingBack: Runnable? = null

    private var lastUrl: String = DISCORD_URL
    private var notificationHandler: WebNotificationHandler? = null
    private val pendingSharedUris = mutableListOf<Uri>()
    private var pendingSharedText: String? = null
    private var awaitingSessionToken = false
    private var inVoiceCall = false
    private var isUnlocked = false
    private var lockPromptShowing = false
    private var biometricCancel: CancellationSignal? = null
    private var pendingPermissionCallback: GeckoSession.PermissionDelegate.Callback? = null
    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null
    private val openDialogs = mutableListOf<AlertDialog>()
    private val crashTimes = ArrayDeque<Long>()

    private var evalReceiver: BroadcastReceiver? = null
    private lateinit var statusSpacer: View
    private lateinit var navSpacer: View
    private lateinit var progressBar: ProgressBar
    private lateinit var offlineOverlay: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(R.layout.activity_main)

        geckoView = findViewById(R.id.geckoview)
        statusSpacer = findViewById(R.id.status_spacer)
        navSpacer = findViewById(R.id.nav_spacer)
        progressBar = findViewById(R.id.progress_bar)
        offlineOverlay = findViewById(R.id.offline_overlay)
        findViewById<View>(R.id.retry_button).setOnClickListener {
            offlineOverlay.visibility = View.GONE
            session.loadUri(lastUrl)
        }
        geckoView.coverUntilFirstPaint(DISCORD_DARK)
        setupEdgeToEdge(findViewById(R.id.root))
        applyBarColors(DISCORD_DARK, DISCORD_DARK)

        // A recreated activity replays its original intent, so only honour a
        // deep link on a fresh start; onNewIntent handles links after that.
        lastUrl = (if (savedInstanceState == null) discordDeepLink(intent) else null)
            ?: savedInstanceState?.getString(KEY_LAST_URL)
            ?: DISCORD_URL

        val rt = runtime ?: GeckoRuntime.create(
            this,
            GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .consoleOutput(true)
                .build()
        ).also {
            val handler = WebNotificationHandler(this)
            it.webNotificationDelegate = handler
            notificationHandler = handler
            runtime = it
        }
        if (notificationHandler == null) {
            notificationHandler = rt.webNotificationDelegate as? WebNotificationHandler
        }

        val sessionSettings = GeckoSessionSettings.Builder()
            .apply {
                resolvedUserAgent()?.let { userAgentOverride(it) }
            }
            // Lay out at device width (honouring <meta viewport>) rather than a
            // 980px desktop canvas.
            .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .allowJavascript(true)
            .build()

        session = GeckoSession(sessionSettings)
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                offlineOverlay.visibility = View.GONE
                progressBar.progress = 5
                progressBar.visibility = View.VISIBLE
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                progressBar.progress = progress
                if (progress >= 100) progressBar.visibility = View.GONE
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                progressBar.visibility = View.GONE
                if (success) {
                    crashTimes.clear()
                    offlineOverlay.visibility = View.GONE
                } else {
                    offlineOverlay.visibility = View.VISIBLE
                }
            }
        }
        session.navigationDelegate = object : GeckoSession.NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                this@MainActivity.canGoBack = canGoBack
                updateBackCallback()
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean
            ) {
                if (!url.isNullOrBlank() && isDiscordUrl(url)) lastUrl = url
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                // Only hand real link clicks and new-window requests to the
                // browser. Redirects and script navigations (OAuth logins that
                // leave discord.com and come back) stay in the app.
                val leavesApp = request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW ||
                    (request.hasUserGesture && !request.isRedirect)
                if (leavesApp && isExternalWebUrl(uri)) {
                    openExternal(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                // GeckoView loads the new window itself, so don't call load here.
                // We have one tab: open in-app links in it after this returns.
                if (isExternalWebUrl(uri)) {
                    openExternal(uri)
                } else if (isAllowedInApp(uri) && isWebUrl(uri)) {
                    handler.post { if (!isDestroyed) session.loadUri(uri) }
                }
                return GeckoResult.fromValue(null)
            }
        }
        session.contentDelegate = object : GeckoSession.ContentDelegate {
            override fun onCrash(session: GeckoSession) {
                Log.w(TAG, "Gecko content process crashed; reloading $lastUrl")
                recoverSession()
            }

            override fun onKill(session: GeckoSession) {
                Log.i(TAG, "Gecko content process killed; reloading $lastUrl")
                recoverSession()
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                enqueueDownload(response)
            }
        }
        session.permissionDelegate = object : GeckoSession.PermissionDelegate {
            // Persistent storage keeps the Discord login across restarts.
            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: GeckoSession.PermissionDelegate.ContentPermission
            ): GeckoResult<Int> = GeckoResult.fromValue(
                if (perm.permission == GeckoSession.PermissionDelegate.PERMISSION_PERSISTENT_STORAGE)
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_ALLOW
                else
                    GeckoSession.PermissionDelegate.ContentPermission.VALUE_PROMPT
            )

            override fun onAndroidPermissionsRequest(
                session: GeckoSession,
                permissions: Array<out String>?,
                callback: GeckoSession.PermissionDelegate.Callback
            ) {
                if (permissions.isNullOrEmpty()) {
                    callback.grant()
                    return
                }
                val missing = permissions.filter {
                    checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
                }
                if (missing.isEmpty()) {
                    callback.grant()
                    return
                }
                pendingPermissionCallback?.reject()
                pendingPermissionCallback = callback
                requestPermissions(missing.toTypedArray(), REQ_PERMISSIONS)
            }

            override fun onMediaPermissionRequest(
                session: GeckoSession,
                uri: String,
                video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                callback: GeckoSession.PermissionDelegate.MediaCallback
            ) {
                if (!isDiscordUrl(uri)) {
                    callback.reject()
                    return
                }
                // Screen/window capture needs MediaProjection, which we don't
                // wire up, so refuse it instead of labelling it "camera".
                if (video?.any { it.source != GeckoSession.PermissionDelegate.MediaSource.SOURCE_CAMERA } == true ||
                    audio?.any { it.source != GeckoSession.PermissionDelegate.MediaSource.SOURCE_MICROPHONE } == true
                ) {
                    callback.reject()
                    return
                }
                val videoSource = video?.firstOrNull { it.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_CAMERA }
                val audioSource = audio?.firstOrNull { it.source == GeckoSession.PermissionDelegate.MediaSource.SOURCE_MICROPHONE }
                val parts = mutableListOf<String>()
                if (audioSource != null) parts += "microphone"
                if (videoSource != null) parts += "camera"
                if (parts.isEmpty()) {
                    callback.reject()
                    return
                }
                showDialog(
                    AlertDialog.Builder(this@MainActivity)
                    .setTitle("Allow ${parts.joinToString(" and ")}?")
                    .setMessage("Discord is requesting access to your ${parts.joinToString(" and ")}.")
                    .setPositiveButton("Allow") { _, _ -> callback.grant(videoSource, audioSource) }
                    .setNegativeButton("Deny") { _, _ -> callback.reject() }
                    .setOnCancelListener { callback.reject() }
                )
            }
        }
        session.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onFilePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                pendingFileResult?.complete(pendingFilePrompt?.dismiss())
                if (pendingSharedUris.isNotEmpty()) {
                    val uris = pendingSharedUris.toTypedArray()
                    pendingSharedUris.clear()
                    val response = if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                        prompt.confirm(this@MainActivity, uris)
                    } else {
                        prompt.confirm(this@MainActivity, uris.first())
                    }
                    return GeckoResult.fromValue(response)
                }
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                pendingFilePrompt = prompt
                pendingFileResult = result

                val intent = if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.FOLDER) {
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                } else {
                    Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        val mimes = acceptMimeTypes(prompt.mimeTypes)
                        type = mimes.singleOrNull() ?: "*/*"
                        if (mimes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
                        if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                }
                return try {
                    startActivityForResult(Intent.createChooser(intent, "Choose file"), REQ_FILE_PICKER)
                    result
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to open file picker", e)
                    pendingFilePrompt = null
                    pendingFileResult = null
                    GeckoResult.fromValue(prompt.dismiss())
                }
            }

            override fun onAlertPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.AlertPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                showDialog(
                    AlertDialog.Builder(this@MainActivity)
                    .setTitle(prompt.title)
                    .setMessage(prompt.message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.complete(prompt.dismiss()) }
                    .setOnCancelListener { result.complete(prompt.dismiss()) }
                )
                return result
            }

            override fun onButtonPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ButtonPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                showDialog(
                    AlertDialog.Builder(this@MainActivity)
                    .setTitle(prompt.title)
                    .setMessage(prompt.message)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.POSITIVE))
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ ->
                        result.complete(prompt.confirm(GeckoSession.PromptDelegate.ButtonPrompt.Type.NEGATIVE))
                    }
                    .setOnCancelListener { result.complete(prompt.dismiss()) }
                )
                return result
            }

            override fun onTextPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.TextPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                val input = EditText(this@MainActivity).apply {
                    setText(prompt.defaultValue ?: "")
                }
                showDialog(
                    AlertDialog.Builder(this@MainActivity)
                    .setTitle(prompt.title)
                    .setMessage(prompt.message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        result.complete(prompt.confirm(input.text.toString()))
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.complete(prompt.dismiss()) }
                    .setOnCancelListener { result.complete(prompt.dismiss()) }
                )
                return result
            }
        }
        session.open(rt)
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) registerEvalReceiver()
        geckoView.setSession(session)

        // Install the mobile layout extension before loading Discord so its
        // content scripts apply to the first page load.
        rt.webExtensionController.ensureBuiltIn(MOBILE_EXT_URI, MOBILE_EXT_ID).accept(
            { ext ->
                if (ext != null) attachMessaging(ext)
                session.loadUri(lastUrl)
            },
            { e ->
                Log.e(TAG, "Failed to install mobile layout extension", e)
                session.loadUri(lastUrl)
            }
        )

        if (prefs.clientMod != Prefs.ClientMod.NONE || prefs.installedModId != null) {
            ModManager.syncSelectedMod(this, rt, prefs) { status -> Log.i(TAG, status) }
        }
        if (prefs.checkUpdatesOnLaunch) {
            UpdateChecker.check(this) { res ->
                if (res is UpdateChecker.Result.UpdateAvailable) {
                    Toast.makeText(this, "GeckoCord ${res.version} available", Toast.LENGTH_LONG).show()
                }
            }
        }
        GatewayService.sync(this)
        if (savedInstanceState == null &&
            (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE)
        ) {
            handleShareIntent(intent)
        }
    }

    private fun resolvedUserAgent(): String? = when (prefs.userAgentMode) {
        Prefs.UserAgentMode.DESKTOP_MOBILE_LAYOUT -> DESKTOP_UA
        Prefs.UserAgentMode.MOBILE_RAW -> null
        Prefs.UserAgentMode.CUSTOM -> prefs.customUserAgent.takeIf { it.isNotBlank() } ?: DESKTOP_UA
    }

    private fun pushConfig() {
        val p = port ?: return
        try {
            p.postMessage(
                JSONObject()
                    .put("type", "config")
                    .put("presetsCss", CssPresets.build(prefs))
                    .put("customCss", prefs.customCss)
                    .put("blockTelemetry", prefs.blockTelemetry)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to push config", e)
        }
    }

    private fun openSettings() {
        startActivityForResult(Intent(this, SettingsActivity::class.java), REQ_SETTINGS)
    }

    private fun attachMessaging(ext: WebExtension) {
        val portDelegate = object : WebExtension.PortDelegate {
            override fun onPortMessage(message: Any, port: WebExtension.Port) {
                val json = message as? JSONObject ?: return
                when (json.optString("type")) {
                    "backResult" -> if (json.optInt("id") == backId) resolveBack(json.optBoolean("handled"))
                    "backState" -> {
                        pageCanHandleBack = json.optBoolean("canHandle")
                        updateBackCallback()
                    }
                    "voiceState" -> {
                        val active = json.optBoolean("active")
                        inVoiceCall = active
                        if (active) {
                            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                VoiceService.start(
                                    this@MainActivity,
                                    muted = json.optBoolean("muted"),
                                    deafened = json.optBoolean("deafened")
                                )
                            }
                        } else {
                            VoiceService.stop(this@MainActivity)
                        }
                    }
                    "openSettings" -> openSettings()
                    "sessionTokenResult" -> {
                        if (!awaitingSessionToken) return
                        awaitingSessionToken = false
                        val token = json.optString("token").trim()
                        if (token.isNotEmpty()) {
                            prefs.gatewayToken = token
                            prefs.pushEnabled = true
                            GatewayService.sync(this@MainActivity)
                            Toast.makeText(this@MainActivity, "Session token saved & encrypted", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Could not read session token", Toast.LENGTH_SHORT).show()
                        }
                    }
                    "evalResult" -> json.optString("result").chunked(3000).forEach { Log.i(EVAL_TAG, it) }
                    "bars" -> {
                        val top = parseCssColor(json.optString("top")) ?: return
                        val bottom = parseCssColor(json.optString("bottom")) ?: top
                        applyBarColors(top, bottom)
                    }
                }
            }

            override fun onDisconnect(port: WebExtension.Port) {
                if (this@MainActivity.port === port) {
                    this@MainActivity.port = null
                    pageCanHandleBack = false
                    updateBackCallback()
                }
            }
        }
        session.webExtensionController.setMessageDelegate(
            ext,
            object : WebExtension.MessageDelegate {
                override fun onConnect(port: WebExtension.Port) {
                    port.setDelegate(portDelegate)
                    this@MainActivity.port = port
                    updateBackCallback()
                    pushConfig()
                    pendingSharedText?.let { text ->
                        pendingSharedText = null
                        port.postMessage(JSONObject().put("type", "insertText").put("text", text))
                    }
                }
            },
            NATIVE_APP
        )
    }

    /**
     * Draw behind the system bars (mandatory from Android 15) and pad the page
     * with spacers instead, so the bars can take the colour of the page edge.
     * The bottom spacer also tracks the keyboard, keeping the composer visible.
     */
    @Suppress("DEPRECATION")
    private fun setupEdgeToEdge(root: View) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.setDecorFitsSystemWindows(false)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            v.setPadding(bars.left, 0, bars.right, 0)
            setHeight(statusSpacer, bars.top)
            setHeight(navSpacer, maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
    }

    private fun setHeight(view: View, height: Int) {
        val lp = view.layoutParams
        if (lp.height != height) {
            lp.height = height
            view.layoutParams = lp
        }
    }

    private fun parseCssColor(css: String): Int? {
        val m = CSS_RGB.find(css) ?: return null
        val (r, g, b) = m.destructured
        return Color.rgb(r.toInt(), g.toInt(), b.toInt())
    }

    private fun isLight(color: Int): Boolean =
        (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255 > 0.6

    @Suppress("DEPRECATION")
    private fun applyBarColors(top: Int, bottom: Int) {
        statusSpacer.setBackgroundColor(top)
        navSpacer.setBackgroundColor(bottom)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.statusBarColor = top
            window.navigationBarColor = bottom
        }
        val lightTop = isLight(top)
        val lightBottom = isLight(bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val flags = (if (lightTop) WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS else 0) or
                (if (lightBottom) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS else 0)
            window.insetsController?.setSystemBarsAppearance(
                flags,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        } else {
            var vis = window.decorView.systemUiVisibility and
                (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR).inv()
            if (lightTop) vis = vis or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (lightBottom) vis = vis or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = vis
        }
    }

    /**
     * Android 13+ (and mandatory for targetSdk 36 on Android 16): register the
     * predictive back callback only while the page or browser history can handle
     * back, so the system can animate back-to-home when on the channel list.
     */
    private fun updateBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val shouldIntercept = if (port != null) pageCanHandleBack else canGoBack
        val cb = backCallback ?: OnBackInvokedCallback { dispatchBack() }.also { backCallback = it }
        if (shouldIntercept && !backCallbackRegistered) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                cb
            )
            backCallbackRegistered = true
        } else if (!shouldIntercept && backCallbackRegistered) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
            backCallbackRegistered = false
        }
    }

    /**
     * Back: let the page handle it first (close a sheet, modal, settings page or
     * member list, or go from a chat back to the channel list). If it doesn't, leave the app.
     */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        dispatchBack()
    }

    private fun dispatchBack() {
        if (pendingBack != null) return
        val p = port ?: return fallbackBack()
        backId++
        val timeout = Runnable { resolveBack(false) }
        pendingBack = timeout
        handler.postDelayed(timeout, BACK_TIMEOUT_MS)
        try {
            p.postMessage(JSONObject().put("type", "back").put("id", backId))
        } catch (e: Exception) {
            Log.w(TAG, "Back message failed", e)
            resolveBack(false)
        }
    }

    private fun resolveBack(handled: Boolean) {
        val pending = pendingBack ?: return
        handler.removeCallbacks(pending)
        pendingBack = null
        if (!handled) fallbackBack()
    }

    private fun fallbackBack() {
        if (port == null && canGoBack) {
            // Off Discord (e.g. a login/captcha page): normal browser back.
            session.goBack()
        } else {
            moveTaskToBack(true)
        }
    }

    private fun discordDeepLink(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val data = intent.dataString ?: return null
        return if (isDiscordUrl(data)) data else null
    }

    private fun isDiscordUrl(url: String): Boolean {
        val host = Uri.parse(url).host?.lowercase() ?: return false
        return host == "discord.com" || host.endsWith(".discord.com") || host == "discord.gg"
    }

    /** Keep Discord, captcha, and non-http(s) internal schemes inside GeckoView. */
    private fun isAllowedInApp(url: String): Boolean {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase() ?: return true
        if (scheme != "http" && scheme != "https") return scheme == "about" || scheme == "data" || scheme == "blob"
        val host = uri.host?.lowercase() ?: return true
        return host == "discord.com" ||
            host.endsWith(".discord.com") ||
            host == "discord.gg" ||
            host.endsWith(".discordapp.com") ||
            host.endsWith(".hcaptcha.com") ||
            host == "hcaptcha.com" ||
            host.endsWith(".recaptcha.net") ||
            host.endsWith(".cloudflare.com")
    }

    private fun isWebUrl(url: String): Boolean {
        val scheme = Uri.parse(url).scheme?.lowercase()
        return scheme == "http" || scheme == "https"
    }

    private fun isExternalWebUrl(url: String): Boolean = isWebUrl(url) && !isAllowedInApp(url)

    /** Track dialogs so onDestroy can dismiss them instead of leaking the window. */
    private fun showDialog(builder: AlertDialog.Builder) {
        val dialog = builder.create()
        dialog.setOnDismissListener { openDialogs.remove(dialog) }
        openDialogs.add(dialog)
        dialog.show()
    }

    /** Turn accept entries like .png, image/png, or image wildcards into picker MIME types. */
    private fun acceptMimeTypes(accept: Array<out String>?): List<String> {
        val map = MimeTypeMap.getSingleton()
        return accept.orEmpty()
            .flatMap { it.split(",") }
            .mapNotNull { entry ->
                val e = entry.trim().lowercase()
                when {
                    e.isEmpty() -> null
                    e.startsWith(".") -> map.getMimeTypeFromExtension(e.substring(1))
                    e.contains("/") -> e
                    else -> map.getMimeTypeFromExtension(e)
                }
            }
            .distinct()
    }

    private fun openExternal(url: String) {
        val target = if (prefs.stripTrackingParams) UrlSanitizer.stripTracking(url) else url
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open external URL: $target", e)
            Toast.makeText(this, "Could not open link", Toast.LENGTH_SHORT).show()
        }
    }

    /** Reload after a crash, but stop if the page crashed 3 times within 30s. */
    private fun recoverSession() {
        val rt = runtime ?: return
        val now = SystemClock.elapsedRealtime()
        while (crashTimes.isNotEmpty() && now - crashTimes.first() > CRASH_WINDOW_MS) crashTimes.removeFirst()
        if (crashTimes.size >= MAX_CRASH_RELOADS) {
            Log.w(TAG, "Gecko content process keeps crashing; not reloading")
            showDialog(
                AlertDialog.Builder(this)
                    .setMessage("This page keeps crashing.")
                    .setPositiveButton("Reload") { _, _ ->
                        crashTimes.clear()
                        if (!session.isOpen) session.open(rt)
                        session.loadUri(lastUrl)
                    }
                    .setNegativeButton(android.R.string.cancel, null)
            )
            return
        }
        crashTimes.addLast(now)
        if (!session.isOpen) session.open(rt)
        session.loadUri(lastUrl)
    }

    /**
     * Save the response body ourselves: DownloadManager would re-fetch the URL
     * without cookies and can't read blob: downloads.
     */
    private fun enqueueDownload(response: WebResponse) {
        val body = response.body
        if (body == null) {
            Toast.makeText(this, "Download failed", Toast.LENGTH_SHORT).show()
            return
        }
        val name = downloadFilename(response)
        val mime = header(response, "Content-Type")
            ?.substringBefore(";")?.trim()?.takeIf { it.contains("/") }
            ?: "application/octet-stream"
        val app = applicationContext
        Thread {
            var saved = false
            try {
                saved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveToMediaStore(app, name, mime, body)
                } else {
                    saveToAppDownloads(app, name, body)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Download failed: $name", e)
            } finally {
                try {
                    body.close()
                } catch (_: Exception) {
                }
            }
            val msg = if (saved) "Saved $name to Downloads" else "Download failed"
            handler.post { Toast.makeText(app, msg, Toast.LENGTH_SHORT).show() }
        }.start()
    }

    private fun header(response: WebResponse, name: String): String? =
        response.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    private fun downloadFilename(response: WebResponse): String {
        val cd = header(response, "Content-Disposition")
        val fromHeader = cd?.let { contentDispositionFilename(it) }
        val fromUrl = try {
            Uri.parse(response.uri).lastPathSegment
        } catch (_: Exception) {
            null
        }
        val raw = fromHeader ?: fromUrl?.takeIf { it.isNotBlank() } ?: "download"
        val clean = raw
            .replace("..", "")
            .filter { it != '/' && it != '\\' && !it.isISOControl() }
            .trim()
        return clean.ifBlank { "download" }
    }

    /** filename*=UTF-8''... wins over filename="..." / filename=... */
    private fun contentDispositionFilename(cd: String): String? {
        Regex("""filename\*\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val v = m.groupValues[1].trim().trim('"')
            val parts = v.split("'", limit = 3)
            val decoded = if (parts.size == 3) {
                val charset = parts[0].ifBlank { "UTF-8" }
                try {
                    percentDecode(parts[2], charset)
                } catch (_: Exception) {
                    percentDecode(parts[2], "UTF-8")
                }
            } else {
                v
            }
            if (decoded.isNotBlank()) return decoded
        }
        Regex("""filename\s*=\s*("(?:[^"\\]|\\.)*"|[^;]+)""", RegexOption.IGNORE_CASE).find(cd)?.let { m ->
            val v = m.groupValues[1].trim().removeSurrounding("\"").replace("\\\"", "\"").trim()
            if (v.isNotBlank()) return v
        }
        return null
    }

    /** Percent-decode without treating '+' as a space. */
    private fun percentDecode(value: String, charset: String): String {
        val bytes = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val b = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (b != null) {
                    bytes.write(b)
                    i += 3
                    continue
                }
            }
            bytes.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
        return String(bytes.toByteArray(), java.nio.charset.Charset.forName(charset))
    }

    private fun saveToMediaStore(app: Context, name: String, mime: String, body: java.io.InputStream): Boolean {
        val resolver = app.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
        try {
            val out = resolver.openOutputStream(uri) ?: throw java.io.IOException("no output stream")
            out.use { body.copyTo(it) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return true
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    /** API 26-28: app-specific downloads dir needs no storage permission. */
    private fun saveToAppDownloads(app: Context, name: String, body: java.io.InputStream): Boolean {
        val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
        dir.mkdirs()
        val file = uniqueFile(dir, name)
        try {
            file.outputStream().use { body.copyTo(it) }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        return true
    }

    private fun uniqueFile(dir: java.io.File, name: String): java.io.File {
        var file = java.io.File(dir, name)
        if (!file.exists()) return file
        val base = name.substringBeforeLast(".", name)
        val ext = name.substringAfterLast(".", "")
        var i = 1
        while (file.exists()) {
            file = java.io.File(dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext")
            i++
        }
        return file
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent) {
        val clickedNotifId = intent.getIntExtra(WebNotificationHandler.EXTRA_WEB_NOTIFICATION_ID, -1)
        if (clickedNotifId != -1) {
            val fallbackUrl = intent.getStringExtra(WebNotificationHandler.EXTRA_WEB_NOTIFICATION_URL)
            intent.removeExtra(WebNotificationHandler.EXTRA_WEB_NOTIFICATION_ID)
            intent.removeExtra(WebNotificationHandler.EXTRA_WEB_NOTIFICATION_URL)
            val handled = notificationHandler?.handleClick(clickedNotifId) == true
            if (!handled && !fallbackUrl.isNullOrBlank() && isDiscordUrl(fallbackUrl)) {
                navigateToUrl(fallbackUrl)
            }
            return
        }
        val dismissedNotifId = intent.getIntExtra(WebNotificationHandler.EXTRA_WEB_NOTIFICATION_DISMISS, -1)
        if (dismissedNotifId != -1) {
            intent.removeExtra(WebNotificationHandler.EXTRA_WEB_NOTIFICATION_DISMISS)
            notificationHandler?.handleDismiss(dismissedNotifId)
            return
        }
        if (intent.getBooleanExtra(VoiceService.EXTRA_DISCONNECT_VOICE, false)) {
            intent.removeExtra(VoiceService.EXTRA_DISCONNECT_VOICE)
            port?.postMessage(JSONObject().put("type", "disconnectVoice"))
            return
        }
        intent.getStringExtra(VoiceService.EXTRA_VOICE_ACTION)?.let { action ->
            intent.removeExtra(VoiceService.EXTRA_VOICE_ACTION)
            val msgType = when (action) {
                VoiceService.VOICE_ACTION_MUTE -> "toggleMute"
                VoiceService.VOICE_ACTION_DEAFEN -> "toggleDeafen"
                else -> null
            }
            if (msgType != null) port?.postMessage(JSONObject().put("type", msgType))
            return
        }
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            handleShareIntent(intent)
            return
        }
        val url = discordDeepLink(intent) ?: return
        navigateToUrl(url)
    }

    private fun navigateToUrl(url: String) {
        lastUrl = url
        val p = port
        if (p != null) {
            try {
                p.postMessage(JSONObject().put("type", "navigate").put("url", url))
                return
            } catch (e: Exception) {
                Log.w(TAG, "SPA navigate failed; falling back to loadUri", e)
            }
        }
        session.loadUri(url)
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (streamUri != null) {
                    pendingSharedUris.clear()
                    pendingSharedUris.add(streamUri)
                    Toast.makeText(this, "Shared file ready — tap attach (+) to send", Toast.LENGTH_LONG).show()
                    return
                }
                val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!sharedText.isNullOrBlank()) {
                    val p = port
                    if (p != null) {
                        p.postMessage(JSONObject().put("type", "insertText").put("text", sharedText))
                    } else {
                        pendingSharedText = sharedText
                    }
                    Toast.makeText(this, "Shared text ready", Toast.LENGTH_SHORT).show()
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    pendingSharedUris.clear()
                    pendingSharedUris.addAll(uris)
                    Toast.makeText(this, "${uris.size} shared files ready — tap attach (+) to send", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LAST_URL, lastUrl)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMISSIONS) return
        val callback = pendingPermissionCallback ?: return
        pendingPermissionCallback = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            callback.grant()
        } else {
            callback.reject()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SETTINGS) {
            pushConfig()
            val rt = runtime ?: return
            val clearCache = data?.getBooleanExtra(SettingsActivity.EXTRA_CLEAR_CACHE, false) == true
            val syncMod = data?.getBooleanExtra(SettingsActivity.EXTRA_SYNC_MOD, false) == true
            val updateMod = data?.getBooleanExtra(SettingsActivity.EXTRA_UPDATE_MOD, false) == true
            val sideloadUrl = data?.getStringExtra(SettingsActivity.EXTRA_SIDELOAD_MOD_URL)
            val grabToken = data?.getBooleanExtra(SettingsActivity.EXTRA_GRAB_SESSION_TOKEN, false) == true
            val needsReload = data?.getBooleanExtra(SettingsActivity.EXTRA_NEEDS_RELOAD, false) == true
            var asyncModOp = false

            if (!sideloadUrl.isNullOrBlank()) {
                asyncModOp = true
                Toast.makeText(this, "Downloading extension…", Toast.LENGTH_SHORT).show()
                ModManager.installFromUrl(this, rt, prefs, sideloadUrl) { status ->
                    Toast.makeText(this, status, Toast.LENGTH_LONG).show()
                    if (needsReload) recreate()
                }
            } else if (updateMod && prefs.clientMod != Prefs.ClientMod.NONE) {
                asyncModOp = true
                Toast.makeText(this, "Updating ${prefs.clientMod.label}…", Toast.LENGTH_SHORT).show()
                ModManager.installLatest(this, rt, prefs, prefs.clientMod) { status ->
                    Toast.makeText(this, status, Toast.LENGTH_LONG).show()
                    if (needsReload) recreate()
                }
            } else if (syncMod) {
                asyncModOp = true
                ModManager.syncSelectedMod(this, rt, prefs) { status ->
                    Toast.makeText(this, status, Toast.LENGTH_SHORT).show()
                    if (needsReload) recreate()
                }
            }

            if (grabToken) {
                val p = port
                if (p != null) {
                    awaitingSessionToken = true
                    p.postMessage(JSONObject().put("type", "readSessionToken"))
                } else {
                    Toast.makeText(this, "Wait for Discord to finish loading first", Toast.LENGTH_SHORT).show()
                }
            }
            if (clearCache) {
                rt.storageController.clearData(org.mozilla.geckoview.StorageController.ClearFlags.ALL_CACHES).accept(
                    { Toast.makeText(this, "Cache cleared", Toast.LENGTH_SHORT).show() },
                    { Log.w(TAG, "Failed to clear cache", it) }
                )
            }
            if (needsReload && !asyncModOp) {
                recreate()
            }
            return
        }
        if (requestCode != REQ_FILE_PICKER) return
        val prompt = pendingFilePrompt
        val result = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null
        if (prompt == null || result == null) return

        if (resultCode != RESULT_OK || data == null) {
            result.complete(prompt.dismiss())
            return
        }
        val clip = data.clipData
        val single = data.data
        val multiple = prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE
        when {
            clip != null && clip.itemCount > 0 && multiple -> {
                val uris = Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                result.complete(prompt.confirm(this, uris))
            }
            clip != null && clip.itemCount > 0 -> result.complete(prompt.confirm(this, clip.getItemAt(0).uri))
            single != null -> result.complete(prompt.confirm(this, single))
            else -> result.complete(prompt.dismiss())
        }
    }

    /**
     * Debug builds: run JS in the page's content script from adb, e.g.
     *   adb shell am broadcast -a dev.geckocord.EVAL --es b64 <base64 of "return document.title">
     * Results are logged under the GeckoCordEval tag.
     */
    private fun registerEvalReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val b64 = intent.getStringExtra("b64") ?: return
                val code = String(Base64.decode(b64, Base64.DEFAULT))
                val p = port ?: return Log.w(EVAL_TAG, "no page connected").let { }
                p.postMessage(JSONObject().put("type", "eval").put("code", code))
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, IntentFilter(EVAL_ACTION), Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, IntentFilter(EVAL_ACTION))
        }
        evalReceiver = receiver
    }

    override fun onResume() {
        super.onResume()
        if (prefs.biometricLockEnabled && !isUnlocked && !isInPictureInPictureMode) {
            geckoView.visibility = View.INVISIBLE
            promptBiometricUnlock()
        } else {
            geckoView.visibility = View.VISIBLE
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !isInPictureInPictureMode) {
            isUnlocked = false
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (inVoiceCall && prefs.pipEnabled && !isInPictureInPictureMode) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(16, 9))
                        .build()
                )
            } catch (e: Exception) {
                Log.w(TAG, "Failed to enter PiP", e)
            }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        val barVis = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        statusSpacer.visibility = barVis
        navSpacer.visibility = barVis
        if (isInPictureInPictureMode) progressBar.visibility = View.GONE
    }

    @Suppress("DEPRECATION")
    private fun promptBiometricUnlock() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || lockPromptShowing) return
        lockPromptShowing = true
        val cancel = CancellationSignal()
        biometricCancel = cancel
        val builder = BiometricPrompt.Builder(this)
            .setTitle("Unlock GeckoCord")
            .setSubtitle("Verify your identity to view Discord")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            )
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            builder.setDeviceCredentialAllowed(true)
        } else {
            builder.setNegativeButton("Exit", mainExecutor) { _, _ ->
                lockPromptShowing = false
                moveTaskToBack(true)
            }
        }
        builder.build().authenticate(
            cancel,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    lockPromptShowing = false
                    biometricCancel = null
                    isUnlocked = true
                    geckoView.visibility = View.VISIBLE
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    lockPromptShowing = false
                    biometricCancel = null
                    if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE ||
                        errorCode == BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT
                    ) {
                        isUnlocked = true
                        geckoView.visibility = View.VISIBLE
                    } else {
                        moveTaskToBack(true)
                    }
                }
            }
        )
    }

    override fun onDestroy() {
        biometricCancel?.cancel()
        biometricCancel = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallbackRegistered = false
        }
        evalReceiver?.let { unregisterReceiver(it) }
        pendingBack?.let { handler.removeCallbacks(it) }
        pendingFileResult?.complete(pendingFilePrompt?.dismiss())
        pendingFilePrompt = null
        pendingFileResult = null
        pendingPermissionCallback?.reject()
        pendingPermissionCallback = null
        openDialogs.toList().forEach { it.dismiss() }
        openDialogs.clear()
        if (isFinishing) VoiceService.stop(this)
        session.close()
        super.onDestroy()
    }
}
