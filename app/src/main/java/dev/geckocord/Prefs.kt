package dev.geckocord

import android.content.Context
import android.content.SharedPreferences

/** Persistent GeckoCord settings backed by SharedPreferences (with Keystore-encrypted token). */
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

    var presetAmoled: Boolean
        get() = sp.getBoolean(KEY_PRESET_AMOLED, false)
        set(value) = sp.edit().putBoolean(KEY_PRESET_AMOLED, value).apply()

    var presetHideUpsells: Boolean
        get() = sp.getBoolean(KEY_PRESET_HIDE_UPSELLS, false)
        set(value) = sp.edit().putBoolean(KEY_PRESET_HIDE_UPSELLS, value).apply()

    var presetCompactChat: Boolean
        get() = sp.getBoolean(KEY_PRESET_COMPACT_CHAT, false)
        set(value) = sp.edit().putBoolean(KEY_PRESET_COMPACT_CHAT, value).apply()

    var stripTrackingParams: Boolean
        get() = sp.getBoolean(KEY_STRIP_TRACKING, true)
        set(value) = sp.edit().putBoolean(KEY_STRIP_TRACKING, value).apply()

    var blockTelemetry: Boolean
        get() = sp.getBoolean(KEY_BLOCK_TELEMETRY, true)
        set(value) = sp.edit().putBoolean(KEY_BLOCK_TELEMETRY, value).apply()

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
        get() {
            val enc = sp.getString(KEY_GATEWAY_TOKEN_ENC, null)
            if (enc != null) return TokenVault.decrypt(enc) ?: ""
            // One-time migration from legacy plaintext storage.
            val legacy = sp.getString(KEY_GATEWAY_TOKEN, null) ?: return ""
            if (legacy.isNotEmpty()) {
                val migrated = TokenVault.encrypt(legacy)
                if (migrated != null) {
                    sp.edit()
                        .putString(KEY_GATEWAY_TOKEN_ENC, migrated)
                        .remove(KEY_GATEWAY_TOKEN)
                        .apply()
                }
            }
            return legacy
        }
        set(value) {
            if (value.isEmpty()) {
                sp.edit().remove(KEY_GATEWAY_TOKEN_ENC).remove(KEY_GATEWAY_TOKEN).apply()
                return
            }
            val enc = TokenVault.encrypt(value)
            if (enc != null) {
                sp.edit().putString(KEY_GATEWAY_TOKEN_ENC, enc).remove(KEY_GATEWAY_TOKEN).apply()
            } else {
                sp.edit().putString(KEY_GATEWAY_TOKEN, value).apply()
            }
        }

    var notifyMentionsOnly: Boolean
        get() = sp.getBoolean(KEY_NOTIFY_MENTIONS_ONLY, true)
        set(value) = sp.edit().putBoolean(KEY_NOTIFY_MENTIONS_ONLY, value).apply()

    var biometricLockEnabled: Boolean
        get() = sp.getBoolean(KEY_BIOMETRIC_LOCK, false)
        set(value) = sp.edit().putBoolean(KEY_BIOMETRIC_LOCK, value).apply()

    var pipEnabled: Boolean
        get() = sp.getBoolean(KEY_PIP_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_PIP_ENABLED, value).apply()

    var unifiedPushEnabled: Boolean
        get() = sp.getBoolean(KEY_UNIFIED_PUSH_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_UNIFIED_PUSH_ENABLED, value).apply()

    var unifiedPushEndpoint: String
        get() = sp.getString(KEY_UNIFIED_PUSH_ENDPOINT, "") ?: ""
        set(value) = sp.edit().putString(KEY_UNIFIED_PUSH_ENDPOINT, value).apply()

    companion object {
        private const val PREFS_NAME = "geckocord_prefs"
        private const val KEY_CLIENT_MOD = "client_mod"
        private const val KEY_CUSTOM_CSS = "custom_css"
        private const val KEY_PRESET_AMOLED = "preset_amoled"
        private const val KEY_PRESET_HIDE_UPSELLS = "preset_hide_upsells"
        private const val KEY_PRESET_COMPACT_CHAT = "preset_compact_chat"
        private const val KEY_STRIP_TRACKING = "strip_tracking"
        private const val KEY_BLOCK_TELEMETRY = "block_telemetry"
        private const val KEY_UA_MODE = "ua_mode"
        private const val KEY_CUSTOM_UA = "custom_ua"
        private const val KEY_INSTALLED_MOD_ID = "installed_mod_id"
        private const val KEY_INSTALLED_MOD_VERSION = "installed_mod_version"
        private const val KEY_CHECK_UPDATES = "check_updates"
        private const val KEY_PUSH_ENABLED = "push_enabled"
        private const val KEY_GATEWAY_TOKEN = "gateway_token"
        private const val KEY_GATEWAY_TOKEN_ENC = "gateway_token_enc"
        private const val KEY_NOTIFY_MENTIONS_ONLY = "notify_mentions_only"
        private const val KEY_BIOMETRIC_LOCK = "biometric_lock"
        private const val KEY_PIP_ENABLED = "pip_enabled"
        private const val KEY_UNIFIED_PUSH_ENABLED = "unified_push_enabled"
        private const val KEY_UNIFIED_PUSH_ENDPOINT = "unified_push_endpoint"

        const val DEFAULT_DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64; rv:162.0) Gecko/20100101 Firefox/162.0"
    }
}
