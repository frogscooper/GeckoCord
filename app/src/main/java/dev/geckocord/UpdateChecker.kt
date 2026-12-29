package dev.geckocord

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Checks GitHub Releases for newer GeckoCord versions. */
object UpdateChecker {
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/frogscooper/GeckoCord/releases/latest"
    private const val TIMEOUT_MS = 8_000

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    sealed class Result {
        data class UpdateAvailable(val version: String, val releaseUrl: String) : Result()
        data class UpToDate(val currentVersion: String) : Result()
        data class NoReleases(val currentVersion: String) : Result()
        data class Error(val message: String) : Result()
    }

    fun currentVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0.0"
    } catch (_: Exception) {
        "0.0.0"
    }

    fun check(context: Context, callback: (Result) -> Unit) {
        val current = currentVersion(context)
        executor.execute {
            val result = fetchLatest(current)
            mainHandler.post { callback(result) }
        }
    }

    private fun fetchLatest(current: String): Result {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "GeckoCord/$current")
            }
            when (conn.responseCode) {
                HttpURLConnection.HTTP_NOT_FOUND -> Result.NoReleases(current)
                HttpURLConnection.HTTP_OK -> {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val tag = json.optString("tag_name").removePrefix("v").trim()
                    val url = json.optString("html_url")
                    if (tag.isNotEmpty() && isNewer(tag, current)) {
                        Result.UpdateAvailable(tag, url)
                    } else {
                        Result.UpToDate(current)
                    }
                }
                else -> Result.Error("HTTP ${conn.responseCode}")
            }
        } catch (e: Exception) {
            Result.Error(e.message ?: "Network error")
        } finally {
            conn?.disconnect()
        }
    }

    internal fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split(".", "-", "+").mapNotNull { it.toIntOrNull() }
        val l = local.split(".", "-", "+").mapNotNull { it.toIntOrNull() }
        val max = maxOf(r.size, l.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }
}
