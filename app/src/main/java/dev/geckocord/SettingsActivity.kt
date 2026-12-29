package dev.geckocord

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Native GeckoCord settings screen for client mods, custom CSS, privacy, User-Agent, and updates. */
class SettingsActivity : Activity() {
    companion object {
        const val EXTRA_NEEDS_RELOAD = "needs_reload"
        const val EXTRA_SYNC_MOD = "sync_mod"
        const val EXTRA_UPDATE_MOD = "update_mod"
        const val EXTRA_SIDELOAD_MOD_URL = "sideload_mod_url"
        const val EXTRA_GRAB_SESSION_TOKEN = "grab_session_token"
        const val EXTRA_CLEAR_CACHE = "clear_cache"

        private val BG = Color.rgb(0x1E, 0x1F, 0x22)
        private val CARD = Color.rgb(0x2B, 0x2D, 0x31)
        private val TEXT_PRIMARY = Color.rgb(0xF2, 0xF3, 0xF5)
        private val TEXT_MUTED = Color.rgb(0xB5, 0xBA, 0xC1)
        private val BLURPLE = Color.rgb(0x58, 0x65, 0xF2)
    }

    private lateinit var prefs: Prefs
    private var needsReload = false
    private var syncMod = false
    private var updateMod = false
    private var sideloadModUrl: String? = null
    private var grabSessionToken = false
    private var clearCache = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val dp = resources.displayMetrics.density
        val px: (Int) -> Int = { v -> (v * dp).toInt() }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(px(16), px(20), px(16), px(24))
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(12), 0, px(16))
        }
        header.addView(TextView(this).apply {
            text = "GeckoCord Settings"
            textSize = 22f
            setTextColor(TEXT_PRIMARY)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeButton("Done", BLURPLE) { finishWithResult() })
        root.addView(header)

        // Client Mod section
        val modCard = makeCard(px)
        modCard.addView(makeSectionTitle("Client Mod"))
        val modStatus = makeMutedText(
            prefs.installedModVersion?.let { "Installed: ${prefs.installedModId} ($it)" }
                ?: "No mod installed. Requires restart/reload to take effect."
        )
        val modGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        Prefs.ClientMod.entries.forEachIndexed { idx, mod ->
            modGroup.addView(RadioButton(this).apply {
                id = 100 + idx
                text = mod.label
                setTextColor(TEXT_PRIMARY)
                isChecked = prefs.clientMod == mod
                setOnClickListener {
                    if (prefs.clientMod != mod) {
                        prefs.clientMod = mod
                        syncMod = true
                        needsReload = true
                        modStatus.text = if (mod == Prefs.ClientMod.NONE) {
                            "Will remove installed mod when returning to Discord."
                        } else {
                            "Will install/switch to ${mod.label} when returning to Discord."
                        }
                    }
                }
            })
        }
        modCard.addView(modGroup)
        modCard.addView(modStatus)
        val modButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(8), 0, 0)
        }
        modButtons.addView(makeButton("Update Mod", BLURPLE) {
            if (prefs.clientMod == Prefs.ClientMod.NONE) {
                Toast.makeText(this, "Select Vencord or Equicord first", Toast.LENGTH_SHORT).show()
                return@makeButton
            }
            updateMod = true
            needsReload = true
            modStatus.text = "Will fetch latest ${prefs.clientMod.label} on return."
        })
        modButtons.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(px(8), 1) })
        modButtons.addView(makeButton("Sideload URL", Color.DKGRAY) {
            val urlInput = EditText(this).apply {
                hint = "https://.../extension-firefox.zip"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            }
            AlertDialog.Builder(this)
                .setTitle("Sideload WebExtension")
                .setMessage("Enter an HTTPS URL to a Firefox .zip or .xpi extension.")
                .setView(urlInput)
                .setPositiveButton("Install") { _, _ ->
                    val url = urlInput.text.toString().trim()
                    if (url.startsWith("https://", ignoreCase = true)) {
                        sideloadModUrl = url
                        needsReload = true
                        modStatus.text = "Will sideload custom extension on return."
                    } else {
                        Toast.makeText(this, "URL must start with https://", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        })
        modCard.addView(modButtons)
        root.addView(modCard)

        // Custom CSS / Theme section
        val cssCard = makeCard(px)
        cssCard.addView(makeSectionTitle("Custom CSS / Theme"))
        cssCard.addView(makeMutedText("Injected directly into Discord web via the mobile extension."))
        val cssInput = EditText(this).apply {
            setText(prefs.customCss)
            hint = "/* e.g. body { --background-primary: #111; } */"
            setHintTextColor(TEXT_MUTED)
            setTextColor(TEXT_PRIMARY)
            setBackgroundColor(BG)
            setPadding(px(12), px(12), px(12), px(12))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(8)
                bottomMargin = px(8)
            }
        }
        cssCard.addView(cssInput)
        val cssButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        cssButtons.addView(makeButton("Save CSS", BLURPLE) {
            prefs.customCss = cssInput.text.toString()
            Toast.makeText(this, "Custom CSS saved", Toast.LENGTH_SHORT).show()
        })
        cssButtons.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(px(8), 1) })
        cssButtons.addView(makeButton("Clear", Color.DKGRAY) {
            cssInput.setText("")
            prefs.customCss = ""
            Toast.makeText(this, "Custom CSS cleared", Toast.LENGTH_SHORT).show()
        })
        cssCard.addView(cssButtons)
        root.addView(cssCard)

        // Theme Presets section
        val presetsCard = makeCard(px)
        presetsCard.addView(makeSectionTitle("Theme & Layout Presets"))
        presetsCard.addView(Switch(this).apply {
            text = "AMOLED true black (#000000)"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.presetAmoled
            setOnCheckedChangeListener { _, checked -> prefs.presetAmoled = checked }
        })
        presetsCard.addView(Switch(this).apply {
            text = "Hide Nitro, Shop & Quest upsells"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.presetHideUpsells
            setOnCheckedChangeListener { _, checked -> prefs.presetHideUpsells = checked }
        })
        presetsCard.addView(Switch(this).apply {
            text = "Compact chat spacing"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.presetCompactChat
            setOnCheckedChangeListener { _, checked -> prefs.presetCompactChat = checked }
        })
        root.addView(presetsCard)

        // Privacy section
        val privacyCard = makeCard(px)
        privacyCard.addView(makeSectionTitle("Privacy"))
        privacyCard.addView(Switch(this).apply {
            text = "Strip tracking params on external links"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.stripTrackingParams
            setOnCheckedChangeListener { _, checked -> prefs.stripTrackingParams = checked }
        })
        privacyCard.addView(Switch(this).apply {
            text = "Block Discord analytics (/api/*/science)"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.blockTelemetry
            setOnCheckedChangeListener { _, checked -> prefs.blockTelemetry = checked }
        })
        root.addView(privacyCard)

        // Security & Android integration section
        val securityCard = makeCard(px)
        securityCard.addView(makeSectionTitle("Security & Calls"))
        securityCard.addView(Switch(this).apply {
            text = "Biometric / PIN app lock"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.biometricLockEnabled
            setOnCheckedChangeListener { _, checked -> prefs.biometricLockEnabled = checked }
        })
        securityCard.addView(Switch(this).apply {
            text = "Auto Picture-in-Picture during calls"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.pipEnabled
            setOnCheckedChangeListener { _, checked -> prefs.pipEnabled = checked }
        })
        root.addView(securityCard)

        // UnifiedPush section (low-battery alternative to GatewayService)
        val upCard = makeCard(px)
        upCard.addView(makeSectionTitle("UnifiedPush (optional)"))
        val upStatus = makeMutedText(
            if (prefs.unifiedPushEndpoint.isNotBlank()) "Registered with distributor."
            else "Requires a UnifiedPush distributor app (e.g. ntfy, Sunup)."
        )
        upCard.addView(Switch(this).apply {
            text = "Enable UnifiedPush connector"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.unifiedPushEnabled
            setOnCheckedChangeListener { _, checked ->
                prefs.unifiedPushEnabled = checked
                if (checked) {
                    UnifiedPushReceiver.register(this@SettingsActivity)
                    upStatus.text = "Registration broadcast sent."
                } else {
                    UnifiedPushReceiver.unregister(this@SettingsActivity)
                    upStatus.text = "Unregistered."
                }
            }
        })
        upCard.addView(upStatus)
        root.addView(upCard)

        // User-Agent section
        val uaCard = makeCard(px)
        uaCard.addView(makeSectionTitle("User-Agent"))
        val customUaInput = EditText(this).apply {
            setText(prefs.customUserAgent)
            hint = Prefs.DEFAULT_DESKTOP_UA
            setHintTextColor(TEXT_MUTED)
            setTextColor(TEXT_PRIMARY)
            setBackgroundColor(BG)
            setPadding(px(12), px(10), px(12), px(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            visibility = if (prefs.userAgentMode == Prefs.UserAgentMode.CUSTOM) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(8)
            }
        }
        val uaGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        Prefs.UserAgentMode.entries.forEachIndexed { idx, mode ->
            uaGroup.addView(RadioButton(this).apply {
                id = 200 + idx
                text = mode.label
                setTextColor(TEXT_PRIMARY)
                isChecked = prefs.userAgentMode == mode
                setOnClickListener {
                    if (prefs.userAgentMode != mode) {
                        prefs.userAgentMode = mode
                        needsReload = true
                    }
                    customUaInput.visibility =
                        if (mode == Prefs.UserAgentMode.CUSTOM) View.VISIBLE else View.GONE
                }
            })
        }
        uaCard.addView(uaGroup)
        uaCard.addView(customUaInput)
        uaCard.addView(makeMutedText("Changes apply after returning to Discord."))
        root.addView(uaCard)

        // Background Push Notifications section (Discord Gateway v10)
        val pushCard = makeCard(px)
        pushCard.addView(makeSectionTitle("Background Push Notifications"))
        pushCard.addView(makeMutedText(
            "Keeps a lightweight Discord Gateway WebSocket open so DMs and mentions arrive when GeckoCord is closed. Your token stays on-device and is never logged."
        ))
        val tokenInput = EditText(this).apply {
            setText(prefs.gatewayToken)
            hint = "Paste Discord user token"
            setHintTextColor(TEXT_MUTED)
            setTextColor(TEXT_PRIMARY)
            setBackgroundColor(BG)
            setPadding(px(12), px(10), px(12), px(10))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = px(8)
                bottomMargin = px(8)
            }
        }
        pushCard.addView(tokenInput)
        val pushSwitch = Switch(this).apply {
            text = "Enable background notifications"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.pushEnabled
            setOnCheckedChangeListener { _, checked ->
                if (checked && tokenInput.text.toString().trim().isEmpty()) {
                    isChecked = false
                    Toast.makeText(this@SettingsActivity, "Enter a token first", Toast.LENGTH_SHORT).show()
                    return@setOnCheckedChangeListener
                }
                prefs.gatewayToken = tokenInput.text.toString().trim()
                prefs.pushEnabled = checked
                GatewayService.sync(this@SettingsActivity)
            }
        }
        pushCard.addView(pushSwitch)
        pushCard.addView(Switch(this).apply {
            text = "Only DMs, mentions, and replies"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.notifyMentionsOnly
            setOnCheckedChangeListener { _, checked -> prefs.notifyMentionsOnly = checked }
        })
        val pushButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(8), 0, 0)
        }
        pushButtons.addView(makeButton("Save Token", BLURPLE) {
            prefs.gatewayToken = tokenInput.text.toString().trim()
            GatewayService.sync(this)
            Toast.makeText(this, "Token saved", Toast.LENGTH_SHORT).show()
        })
        pushButtons.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(px(8), 1) })
        pushButtons.addView(makeButton("Clear Token", Color.DKGRAY) {
            tokenInput.setText("")
            prefs.gatewayToken = ""
            prefs.pushEnabled = false
            pushSwitch.isChecked = false
            GatewayService.stop(this)
            Toast.makeText(this, "Token cleared", Toast.LENGTH_SHORT).show()
        })
        pushCard.addView(pushButtons)
        pushCard.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, px(8)) })
        pushCard.addView(makeButton("Use Current Session Token", Color.rgb(0x3B, 0xA5, 0x5D)) {
            grabSessionToken = true
            finishWithResult()
        })
        root.addView(pushCard)

        // Maintenance & Updates section
        val utilCard = makeCard(px)
        utilCard.addView(makeSectionTitle("Updates & Maintenance"))
        utilCard.addView(Switch(this).apply {
            text = "Check for updates on launch"
            setTextColor(TEXT_PRIMARY)
            isChecked = prefs.checkUpdatesOnLaunch
            setOnCheckedChangeListener { _, checked -> prefs.checkUpdatesOnLaunch = checked }
        })
        val versionText = makeMutedText("Current version: ${UpdateChecker.currentVersion(this)}")
        utilCard.addView(versionText)

        val utilButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(8), 0, 0)
        }
        utilButtons.addView(makeButton("Check Updates", BLURPLE) {
            Toast.makeText(this, "Checking GitHub Releases…", Toast.LENGTH_SHORT).show()
            UpdateChecker.check(this) { res ->
                when (res) {
                    is UpdateChecker.Result.UpdateAvailable -> {
                        Toast.makeText(this, "Update ${res.version} available!", Toast.LENGTH_LONG).show()
                        if (res.releaseUrl.isNotBlank()) {
                            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(res.releaseUrl))) }
                        }
                    }
                    is UpdateChecker.Result.UpToDate ->
                        Toast.makeText(this, "Up to date (${res.currentVersion})", Toast.LENGTH_SHORT).show()
                    is UpdateChecker.Result.NoReleases ->
                        Toast.makeText(this, "No published releases yet (${res.currentVersion})", Toast.LENGTH_SHORT).show()
                    is UpdateChecker.Result.Error ->
                        Toast.makeText(this, "Update check failed: ${res.message}", Toast.LENGTH_SHORT).show()
                }
            }
        })
        utilButtons.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(px(8), 1) })
        utilButtons.addView(makeButton("Clear Cache", Color.rgb(0xDA, 0x37, 0x3C)) {
            clearCache = true
            needsReload = true
            Toast.makeText(this, "Cache will be cleared on return", Toast.LENGTH_SHORT).show()
        })
        utilCard.addView(utilButtons)
        root.addView(utilCard)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(BG)
            addView(root)
        }
        setContentView(scroll)

        // Store custom UA on pause/finish.
        window.decorView.tag = customUaInput
    }

    private fun finishWithResult() {
        val customUaInput = window.decorView.tag as? EditText
        if (customUaInput != null) {
            val newUa = customUaInput.text.toString().trim()
            if (newUa != prefs.customUserAgent) {
                prefs.customUserAgent = newUa
                if (prefs.userAgentMode == Prefs.UserAgentMode.CUSTOM) needsReload = true
            }
        }
        setResult(
            RESULT_OK,
            Intent()
                .putExtra(EXTRA_NEEDS_RELOAD, needsReload)
                .putExtra(EXTRA_SYNC_MOD, syncMod)
                .putExtra(EXTRA_UPDATE_MOD, updateMod)
                .putExtra(EXTRA_SIDELOAD_MOD_URL, sideloadModUrl)
                .putExtra(EXTRA_GRAB_SESSION_TOKEN, grabSessionToken)
                .putExtra(EXTRA_CLEAR_CACHE, clearCache)
        )
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        finishWithResult()
    }

    private fun makeCard(px: (Int) -> Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(CARD)
        setPadding(px(14), px(14), px(14), px(14))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(12) }
    }

    private fun makeSectionTitle(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(TEXT_PRIMARY)
        setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun makeMutedText(label: String): TextView = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(TEXT_MUTED)
        setPadding(0, 6, 0, 6)
    }

    private fun makeButton(label: String, bgColor: Int, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(TEXT_PRIMARY)
        setBackgroundColor(bgColor)
        setPadding(28, 12, 28, 12)
        setOnClickListener { onClick() }
    }
}
