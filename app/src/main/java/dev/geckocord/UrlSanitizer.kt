package dev.geckocord

import android.net.Uri

/** Strips common marketing/tracking query parameters from outbound URLs. */
object UrlSanitizer {
    private val TRACKING_PARAMS = setOf(
        "fbclid",
        "gclid",
        "gclsrc",
        "dclid",
        "msclkid",
        "si",
        "igshid",
        "igsh",
        "mc_cid",
        "mc_eid",
        "ref_src",
        "ref_url",
        "spm",
        "_ga",
        "_gl",
        "feature",
        "s",
    )

    fun stripTracking(rawUrl: String): String {
        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return rawUrl
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return rawUrl
        val names = uri.queryParameterNames
        if (names.isEmpty()) return rawUrl

        val kept = names.filterNot { isTrackingParam(it) }
        if (kept.size == names.size) return rawUrl

        val builder = uri.buildUpon().clearQuery()
        for (name in kept) {
            for (value in uri.getQueryParameters(name)) {
                builder.appendQueryParameter(name, value)
            }
        }
        return builder.build().toString()
    }

    internal fun isTrackingParam(name: String): Boolean {
        val lower = name.lowercase()
        return lower.startsWith("utm_") || lower in TRACKING_PARAMS
    }
}
