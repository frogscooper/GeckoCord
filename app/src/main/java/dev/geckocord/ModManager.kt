package dev.geckocord

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.mozilla.geckoview.GeckoRuntime
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Manages optional Vencord/Equicord WebExtensions inside GeckoView.
 *
 * Neither Vendicated/Vencord nor Equicord/Equicord publishes a signed `.xpi`
 * on GitHub Releases — both publish an unsigned `extension-firefox.zip`.
 * ModManager downloads and extracts that zip into `filesDir/mods/<mod>/`,
 * reads the real version & gecko ID from `manifest.json`, and loads it via
 * `WebExtensionController.ensureBuiltIn("file://<dir>/", id)`.
 */
object ModManager {
    private const val TAG = "GeckoCordMods"
    private const val TIMEOUT_MS = 20_000
    private const val FIREFOX_ZIP_NAME = "extension-firefox.zip"

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    data class ReleaseAsset(val tag: String, val downloadUrl: String)
    private data class ExtractedMod(val dir: File, val id: String, val version: String)

    fun syncSelectedMod(
        context: Context,
        runtime: GeckoRuntime,
        prefs: Prefs,
        onComplete: (status: String) -> Unit = {}
    ) {
        val appContext = context.applicationContext
        val target = prefs.clientMod
        val currentId = prefs.installedModId

        if (target == Prefs.ClientMod.NONE) {
            if (currentId != null) {
                uninstallById(runtime, currentId) {
                    clearModDirs(appContext)
                    prefs.installedModId = null
                    prefs.installedModVersion = null
                    onComplete("Client mod removed")
                }
            } else {
                onComplete("No client mod enabled")
            }
            return
        }

        val afterCleanup: () -> Unit = {
            val expectedDir = modDir(appContext, target)
            val expectedId = prefs.installedModId ?: target.extensionId
            if (expectedId != null && File(expectedDir, "manifest.json").isFile) {
                ensureLocal(runtime, expectedDir, expectedId, prefs, target, onComplete)
            } else {
                installLatest(appContext, runtime, prefs, target, onComplete)
            }
        }

        if (currentId != null && currentId != target.extensionId) {
            uninstallById(runtime, currentId) {
                clearModDirs(appContext)
                prefs.installedModId = null
                prefs.installedModVersion = null
                afterCleanup()
            }
        } else {
            afterCleanup()
        }
    }

    fun installLatest(
        context: Context,
        runtime: GeckoRuntime,
        prefs: Prefs,
        mod: Prefs.ClientMod,
        onComplete: (status: String) -> Unit
    ) {
        val appContext = context.applicationContext
        val repo = mod.releaseRepo ?: return onComplete("No release repo for ${mod.label}")
        executor.execute {
            val asset = fetchFirefoxAsset(repo)
            val extracted = if (asset != null) {
                downloadAndExtract(appContext, mod, asset.downloadUrl, asset.tag)
            } else {
                null
            }
            mainHandler.post {
                if (asset == null) {
                    onComplete("No Firefox extension asset found for ${mod.label}")
                    return@post
                }
                if (extracted == null) {
                    onComplete("Failed to download or extract ${mod.label}")
                    return@post
                }
                ensureLocal(runtime, extracted.dir, extracted.id, prefs, mod) { status ->
                    if (status.startsWith("Failed")) {
                        onComplete(status)
                    } else {
                        prefs.installedModVersion = extracted.version
                        onComplete("Installed ${mod.label} ${extracted.version}")
                    }
                }
            }
        }
    }

    /** Sideload any Firefox WebExtension `.zip`/`.xpi` from a user-supplied HTTPS URL. */
    fun installFromUrl(
        context: Context,
        runtime: GeckoRuntime,
        prefs: Prefs,
        url: String,
        onComplete: (status: String) -> Unit
    ) {
        val appContext = context.applicationContext
        val clean = url.trim()
        if (!clean.startsWith("https://", ignoreCase = true)) {
            onComplete("Extension URL must start with https://")
            return
        }
        executor.execute {
            val extracted = downloadAndExtract(appContext, Prefs.ClientMod.NONE, clean, "custom")
            mainHandler.post {
                if (extracted == null) {
                    onComplete("Failed to download or extract extension")
                    return@post
                }
                val prevId = prefs.installedModId
                val finish: () -> Unit = {
                    ensureLocal(runtime, extracted.dir, extracted.id, prefs, Prefs.ClientMod.NONE) { status ->
                        if (status.startsWith("Failed")) {
                            onComplete(status)
                        } else {
                            prefs.installedModVersion = extracted.version
                            onComplete("Installed ${extracted.id} ${extracted.version}")
                        }
                    }
                }
                if (prevId != null && prevId != extracted.id) {
                    uninstallById(runtime, prevId, finish)
                } else {
                    finish()
                }
            }
        }
    }

    private fun ensureLocal(
        runtime: GeckoRuntime,
        dir: File,
        extId: String,
        prefs: Prefs,
        mod: Prefs.ClientMod,
        onComplete: (status: String) -> Unit
    ) {
        val uri = Uri.fromFile(dir).toString().let { if (it.endsWith("/")) it else "$it/" }
        runtime.webExtensionController.ensureBuiltIn(uri, extId).accept(
            { ext ->
                if (ext != null) {
                    prefs.installedModId = ext.id
                    val ver = prefs.installedModVersion ?: ""
                    Log.i(TAG, "Loaded ${mod.label} $ver (${ext.id}) from $uri")
                    onComplete("${mod.label} ${ver.ifBlank { "active" }}")
                } else {
                    onComplete("Failed to load ${mod.label}")
                }
            },
            { e ->
                Log.e(TAG, "Failed to load ${mod.label} from $uri", e)
                onComplete("Failed to load ${mod.label}: ${e?.message ?: "unknown error"}")
            }
        )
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

    private fun fetchFirefoxAsset(repo: String): ReleaseAsset? {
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
            val tag = json.optString("tag_name").trim()
            val assets = json.optJSONArray("assets") ?: return null
            var fallbackXpi: ReleaseAsset? = null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name").lowercase()
                val url = a.optString("browser_download_url")
                if (url.isEmpty()) continue
                if (name == FIREFOX_ZIP_NAME) {
                    return ReleaseAsset(tag, url)
                }
                if (fallbackXpi == null && name.endsWith(".xpi")) {
                    fallbackXpi = ReleaseAsset(tag, url)
                }
            }
            fallbackXpi
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch release for $repo", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun downloadAndExtract(
        context: Context,
        mod: Prefs.ClientMod,
        downloadUrl: String,
        fallbackTag: String
    ): ExtractedMod? {
        val targetDir = modDir(context, mod)
        val tmpDir = File(context.filesDir, "mods/${mod.name.lowercase()}_tmp")
        return try {
            if (tmpDir.exists()) tmpDir.deleteRecursively()
            tmpDir.mkdirs()
            val canonicalBase = tmpDir.canonicalPath + File.separator

            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", "GeckoCord")
            }
            try {
                if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
                ZipInputStream(conn.inputStream.buffered()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val outFile = File(tmpDir, entry.name)
                        if (!outFile.canonicalPath.startsWith(canonicalBase)) {
                            throw SecurityException("Blocked zip path traversal: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { zis.copyTo(it) }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } finally {
                conn.disconnect()
            }

            val manifestFile = File(tmpDir, "manifest.json")
            if (!manifestFile.isFile) return null
            val manifest = JSONObject(manifestFile.readText())
            val id = manifest.optJSONObject("browser_specific_settings")
                ?.optJSONObject("gecko")
                ?.optString("id")
                ?.takeIf { it.isNotBlank() }
                ?: mod.extensionId
                ?: return null
            val version = manifest.optString("version").takeIf { it.isNotBlank() } ?: fallbackTag

            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!tmpDir.renameTo(targetDir)) return null
            ExtractedMod(targetDir, id, version)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to download/extract ${mod.label}", e)
            tmpDir.deleteRecursively()
            null
        }
    }

    private fun modDir(context: Context, mod: Prefs.ClientMod): File =
        File(context.filesDir, "mods/${mod.name.lowercase()}")

    private fun clearModDirs(context: Context) {
        val root = File(context.filesDir, "mods")
        if (root.exists()) root.deleteRecursively()
    }
}
