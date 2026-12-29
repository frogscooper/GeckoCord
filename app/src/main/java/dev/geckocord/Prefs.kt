package dev.geckocord

import android.content.Context
import android.content.SharedPreferences

/** Persistent GeckoCord settings backed by SharedPreferences. */
class Prefs(context: Context) {
    enum class ClientMod(val label: String, val extensionId: String?, val releaseRepo: String?) {
        NONE("None", null, null),
        VENCORD("Vencord", "vencord-firefox@vendicated.dev", "Vendicated/Vencord"),
        EQUICORD("Equicord", "firefox@equicord.org", "Equicord/Equicord"),
    }

    enum class UserAgentMode(val label: String) {
        DESKTOP_MOBILE_LAYOUT("Desktop UA (phone layout)"),
        MOBILE_RAW("Mobile UA (raw Discord)"),
        CUSTOM("Custom User-Agent"),
    }

    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var clientMod: ClientMod
        get() = sp.getString(KEY_CLIENT_MOD, null)
            ?.let { runCatching { ClientMod.valueOf(it) }.getOrNull() }
            ?: ClientMod.NONE
        set(value) = sp.edit().putString(KEY_CLIENT_MOD, value.name).apply()

    var customCss: String
        get() = sp.getString(KEY_CUSTOM_CSS, "") ?: ""
        set(value) = sp.edit().putString(KEY_CUSTOM_CSS, value).apply()

    var userAgentMode: UserAgentMode
        get() = sp.getString(KEY_UA_MODE, null)
            ?.let { runCatching { UserAgentMode.valueOf(it) }.getOrNull() }
            ?: UserAgentMode.DESKTOP_MOBILE_LAYOUT
        set(value) = sp.edit().putString(KEY_UA_MODE, value.name).apply()

    var customUserAgent: String
        get() = sp.getString(KEY_CUSTOM_UA, "") ?: ""
        set(value) = sp.edit().putString(KEY_CUSTOM_UA, value).apply()

    var installedModId: String?
        get() = sp.getString(KEY_INSTALLED_MOD_ID, null)
        set(value) = sp.edit().putString(KEY_INSTALLED_MOD_ID, value).apply()

    var installedModVersion: String?
        get() = sp.getString(KEY_INSTALLED_MOD_VERSION, null)
        set(value) = sp.edit().putString(KEY_INSTALLED_MOD_VERSION, value).apply()

    var checkUpdatesOnLaunch: Boolean
        get() = sp.getBoolean(KEY_CHECK_UPDATES, false)
        set(value) = sp.edit().putBoolean(KEY_CHECK_UPDATES, value).apply()

    var pushEnabled: Boolean
        get() = sp.getBoolean(KEY_PUSH_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_PUSH_ENABLED, value).apply()

    var gatewayToken: String
        get() = sp.getString(KEY_GATEWAY_TOKEN, "") ?: ""
        set(value) = sp.edit().putString(KEY_GATEWAY_TOKEN, value).apply()

    var notifyMentionsOnly: Boolean
        get() = sp.getBoolean(KEY_NOTIFY_MENTIONS_ONLY, true)
        set(value) = sp.edit().putBoolean(KEY_NOTIFY_MENTIONS_ONLY, value).apply()

    companion object {
        private const val PREFS_NAME = "geckocord_prefs"
        private const val KEY_CLIENT_MOD = "client_mod"
        private const val KEY_CUSTOM_CSS = "custom_css"
        private const val KEY_UA_MODE = "ua_mode"
        private const val KEY_CUSTOM_UA = "custom_ua"
        private const val KEY_INSTALLED_MOD_ID = "installed_mod_id"
        private const val KEY_INSTALLED_MOD_VERSION = "installed_mod_version"
        private const val KEY_CHECK_UPDATES = "check_updates"
        private const val KEY_PUSH_ENABLED = "push_enabled"
        private const val KEY_GATEWAY_TOKEN = "gateway_token"
        private const val KEY_NOTIFY_MENTIONS_ONLY = "notify_mentions_only"

        const val DEFAULT_DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64; rv:162.0) Gecko/20100101 Firefox/162.0"
    }
}
