package dev.geckocord

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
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
        private const val KEY_LAST_URL = "last_url"
        private val DISCORD_DARK = Color.rgb(0x1E, 0x1F, 0x22)
        private val CSS_RGB = Regex("""rgba?\(\s*(\d+)[,\s]+(\d+)[,\s]+(\d+)""")
    }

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
    private var pendingPermissionCallback: GeckoSession.PermissionDelegate.Callback? = null
    private var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    private var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null

    private var evalReceiver: BroadcastReceiver? = null
    private lateinit var statusSpacer: View
    private lateinit var navSpacer: View
    private lateinit var progressBar: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        geckoView = findViewById(R.id.geckoview)
        statusSpacer = findViewById(R.id.status_spacer)
        navSpacer = findViewById(R.id.nav_spacer)
        progressBar = findViewById(R.id.progress_bar)
        geckoView.coverUntilFirstPaint(DISCORD_DARK)
        setupEdgeToEdge(findViewById(R.id.root))
        applyBarColors(DISCORD_DARK, DISCORD_DARK)

        lastUrl = discordDeepLink(intent)
            ?: savedInstanceState?.getString(KEY_LAST_URL)
            ?: DISCORD_URL

        val rt = runtime ?: GeckoRuntime.create(
            this,
            GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .consoleOutput(true)
                .build()
        ).also { runtime = it }

        val sessionSettings = GeckoSessionSettings.Builder()
            .userAgentOverride(DESKTOP_UA)
            // Lay out at device width (honouring <meta viewport>) rather than a
            // 980px desktop canvas.
            .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .allowJavascript(true)
            .build()

        session = GeckoSession(sessionSettings)
        session.progressDelegate = object : GeckoSession.ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                progressBar.progress = 5
                progressBar.visibility = View.VISIBLE
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                progressBar.progress = progress
                if (progress >= 100) progressBar.visibility = View.GONE
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                progressBar.visibility = View.GONE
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
                hasUserGesture: Boolean?
            ) {
                if (!url.isNullOrBlank() && isDiscordUrl(url)) lastUrl = url
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: GeckoSession.NavigationDelegate.LoadRequest
            ): GeckoResult<AllowOrDeny> {
                val uri = request.uri
                if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW && !isDiscordUrl(uri)) {
                    openExternal(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                if (!isAllowedInApp(uri)) {
                    openExternal(uri)
                    return GeckoResult.fromValue(AllowOrDeny.DENY)
                }
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                if (isDiscordUrl(uri)) {
                    session.loadUri(uri)
                } else {
                    openExternal(uri)
                }
                return null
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
                val videoSource = video?.firstOrNull()
                val audioSource = audio?.firstOrNull()
                val parts = mutableListOf<String>()
                if (audioSource != null) parts += "microphone"
                if (videoSource != null) parts += "camera"
                if (parts.isEmpty()) {
                    callback.reject()
                    return
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Allow ${parts.joinToString(" and ")}?")
                    .setMessage("Discord is requesting access to your ${parts.joinToString(" and ")}.")
                    .setPositiveButton("Allow") { _, _ -> callback.grant(videoSource, audioSource) }
                    .setNegativeButton("Deny") { _, _ -> callback.reject() }
                    .setOnCancelListener { callback.reject() }
                    .show()
            }
        }
        session.promptDelegate = object : GeckoSession.PromptDelegate {
            override fun onFilePrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.FilePrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                pendingFileResult?.complete(pendingFilePrompt?.dismiss())
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                pendingFilePrompt = prompt
                pendingFileResult = result

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    val mime = prompt.mimeTypes?.singleOrNull()?.takeIf { it.isNotBlank() } ?: "*/*"
                    type = mime
                    if (!prompt.mimeTypes.isNullOrEmpty() && prompt.mimeTypes!!.size > 1) {
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, prompt.mimeTypes)
                    }
                    if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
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
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(prompt.title)
                    .setMessage(prompt.message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.complete(prompt.dismiss()) }
                    .setOnCancelListener { result.complete(prompt.dismiss()) }
                    .show()
                return result
            }

            override fun onButtonPrompt(
                session: GeckoSession,
                prompt: GeckoSession.PromptDelegate.ButtonPrompt
            ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                val result = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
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
                    .show()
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
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(prompt.title)
                    .setMessage(prompt.message)
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        result.complete(prompt.confirm(input.text.toString()))
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.complete(prompt.dismiss()) }
                    .setOnCancelListener { result.complete(prompt.dismiss()) }
                    .show()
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

        // Future: runtime!!.webExtensionController.ensureBuiltIn(
        //     "resource://android/assets/vencord/", "vencord@geckocord")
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

    private fun openExternal(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open external URL: $url", e)
            Toast.makeText(this, "Could not open link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun recoverSession() {
        val rt = runtime ?: return
        if (!session.isOpen) session.open(rt)
        session.loadUri(lastUrl)
    }

    private fun enqueueDownload(response: WebResponse) {
        val uri = try {
            Uri.parse(response.uri)
        } catch (_: Exception) {
            return
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            openExternal(response.uri)
            return
        }
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val req = DownloadManager.Request(uri)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            val fileName = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "download"
            req.setTitle(fileName)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
            response.headers["content-type"]?.let { req.setMimeType(it) }
            dm.enqueue(req)
            Toast.makeText(this, "Downloading $fileName…", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.w(TAG, "DownloadManager failed, falling back to browser", e)
            openExternal(response.uri)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = discordDeepLink(intent) ?: return
        lastUrl = url
        session.loadUri(url)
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
        when {
            clip != null && clip.itemCount > 0 -> {
                val uris = Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
                result.complete(prompt.confirm(this, uris))
            }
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

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
            backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
            backCallbackRegistered = false
        }
        evalReceiver?.let { unregisterReceiver(it) }
        pendingBack?.let { handler.removeCallbacks(it) }
        pendingFileResult?.complete(pendingFilePrompt?.dismiss())
        pendingFilePrompt = null
        pendingFileResult = null
        session.close()
        super.onDestroy()
    }
}
