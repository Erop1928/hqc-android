package one.hqc.app

import android.content.Context
import android.net.Uri

/** The hub the app shows: its origin, kept between launches. */
class Hub(context: Context) {
    private val prefs = context.getSharedPreferences("hub", Context.MODE_PRIVATE)

    var origin: String?
        get() = prefs.getString("origin", null)
        set(v) = prefs.edit().putString("origin", v).apply()

    /** The keyboard's last height in px: the media panel takes its place. */
    var keyboardHeight: Int
        get() = prefs.getInt("keyboard", 0)
        set(v) = prefs.edit().putInt("keyboard", v).apply()

    /** True for an address on the hub's own origin. */
    fun owns(url: String): Boolean {
        val o = origin ?: return false
        return url == o || url.startsWith("$o/") || url.startsWith("$o?") || url.startsWith("$o#")
    }

    companion object {
        /** `hqc.example.com` → `https://hqc.example.com`; the path, query and a trailing `/` go. */
        fun normalize(input: String): String? {
            var s = input.trim()
            if (s.isEmpty()) return null
            if (!s.contains("://")) s = "https://$s"
            val u = Uri.parse(s)
            val scheme = u.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = u.host ?: return null
            val port = if (u.port != -1) ":${u.port}" else ""
            return "$scheme://${host.lowercase()}$port"
        }
    }
}
