package dev.geckocord

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Manages optional Vencord/Equicord WebExtensions inside GeckoView.
 *
 * Installs the latest Firefox `.xpi` asset from the mod's GitHub Releases
 * via WebExtensionController.install(), and removes it when switching to
 * another mod or None.
 */
object ModManager {
    private const val TAG = "GeckoCordMods"
    private const val TIMEOUT_MS = 10_000

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    data class ReleaseAsset(val version: String, val downloadUrl: String)

    fun syncSelectedMod(
        runtime: GeckoRuntime,
        prefs: Prefs,
        onComplete: (status: String) -> Unit = {}
    ) {
        val target = prefs.clientMod
        val currentId = prefs.installedModId

        if (target == Prefs.ClientMod.NONE) {
            if (currentId != null) {
                uninstallById(runtime, currentId) {
                    prefs.installedModId = null
                    prefs.installedModVersion = null
                    onComplete("Client mod removed")
                }
            } else {
                onComplete("No client mod enabled")
            }
            return
        }

        // Remove the previous mod if the user switched between Vencord and Equicord.
        val afterCleanup: () -> Unit = {
            if (prefs.installedModId == target.extensionId && prefs.installedModVersion != null) {
                onComplete("${target.label} ${prefs.installedModVersion} active")
            } else {
                installLatest(runtime, prefs, target, onComplete)
            }
        }

        if (currentId != null && currentId != target.extensionId) {
            uninstallById(runtime, currentId) {
                prefs.installedModId = null
                prefs.installedModVersion = null
                afterCleanup()
            }
        } else {
            afterCleanup()
        }
    }

    fun installLatest(
        runtime: GeckoRuntime,
        prefs: Prefs,
        mod: Prefs.ClientMod,
        onComplete: (status: String) -> Unit
    ) {
        val repo = mod.releaseRepo ?: return onComplete("No release repo for ${mod.label}")
        executor.execute {
            val asset = fetchXpiAsset(repo)
            mainHandler.post {
                if (asset == null) {
                    onComplete("No Firefox .xpi release found for ${mod.label}")
                    return@post
                }
                runtime.webExtensionController.install(asset.downloadUrl).accept(
                    { ext ->
                        if (ext != null) {
                            prefs.installedModId = ext.id
                            prefs.installedModVersion = asset.version
                            Log.i(TAG, "Installed ${mod.label} ${asset.version} (${ext.id})")
                            onComplete("Installed ${mod.label} ${asset.version}")
                        } else {
                            onComplete("Failed to install ${mod.label}")
                        }
                    },
                    { e ->
                        Log.e(TAG, "Failed to install ${mod.label}", e)
                        onComplete("Install failed: ${e?.message ?: "unknown error"}")
                    }
                )
            }
        }
    }

    fun uninstallById(runtime: GeckoRuntime, id: String, onDone: () -> Unit) {
        runtime.webExtensionController.list().accept(
            { list ->
                val ext = list?.firstOrNull { it.id == id }
                if (ext == null) {
                    onDone()
                    return@accept
                }
                runtime.webExtensionController.uninstall(ext).accept(
                    {
                        Log.i(TAG, "Uninstalled extension $id")
                        onDone()
                    },
                    { e ->
                        Log.w(TAG, "Failed to uninstall $id", e)
                        onDone()
                    }
                )
            },
            { e ->
                Log.w(TAG, "Failed to list extensions", e)
                onDone()
            }
        )
    }

    private fun fetchXpiAsset(repo: String): ReleaseAsset? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "GeckoCord")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val version = json.optString("tag_name").removePrefix("v").trim()
            val assets = json.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name").lowercase()
                if (name.endsWith(".xpi") && (name.contains("firefox") || !name.contains("chrome"))) {
                    val url = a.optString("browser_download_url")
                    if (url.isNotEmpty()) return ReleaseAsset(version, url)
                }
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch release for $repo", e)
            null
        } finally {
            conn?.disconnect()
        }
    }
}
