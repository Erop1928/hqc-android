package one.hqc.app

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.webkit.CookieManager
import androidx.browser.customtabs.CustomTabsIntent
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The hub's native sign-in (SPEC §6, `/api/native/login`): the identity provider's page opens in
 * the system browser (Google refuses a sign-in inside a WebView), the hub sends the browser back
 * to `hqc-app://signed-in?code=…&state=…`, and the app trades the one-time code and its verifier
 * for the credential the front proxy wants, which goes into the WebView's cookies.
 */
class SignIn(private val context: Context) {
    private val prefs = context.getSharedPreferences("sign-in", Context.MODE_PRIVATE)

    /** Opens the hub's sign-in in a Custom Tab. The verifier waits in the preferences: Android
     *  may recreate the activity while the browser is in front. */
    fun start(origin: String) {
        val verifier = random(32)
        val state = random(16)
        prefs.edit().putString("verifier", verifier).putString("state", state).putString("origin", origin).apply()
        val challenge = b64(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val url = Uri.parse("$origin/api/native/login").buildUpon()
            .appendQueryParameter("challenge", challenge)
            .appendQueryParameter("state", state)
            .build()
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, url)
    }

    /**
     * Finishes a sign-in from its redirect, on a background thread: the credential goes into the
     * WebView's cookies for the hub. Returns null on success, else what went wrong.
     */
    fun finish(redirect: Uri): String? {
        val verifier = prefs.getString("verifier", null) ?: return "no sign-in was started"
        val state = prefs.getString("state", null)
        val origin = prefs.getString("origin", null) ?: return "no hub"
        prefs.edit().clear().apply()
        if (redirect.getQueryParameter("state") != state) return "the answer is of another sign-in"
        val code = redirect.getQueryParameter("code") ?: return "no code in the answer"

        val conn = URL("$origin/worker/native/token").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use {
                it.write(JSONObject().put("code", code).put("verifier", verifier).toString().toByteArray())
            }
            val status = conn.responseCode
            val body = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) return "HTTP $status ${body.take(200)}"
            val json = JSONObject(body)
            val cookie = json.optString("cookie", "")
            val cookies = CookieManager.getInstance()
            when {
                cookie.isNotEmpty() -> {
                    // `a=1; b=2`: every cookie the proxy forwarded, set back on the hub's origin.
                    val secure = if (origin.startsWith("https://")) "; Secure" else ""
                    for (pair in cookie.split("; ")) {
                        if (!pair.contains('=')) continue
                        cookies.setCookie(origin, "$pair; Path=/$secure; Max-Age=31536000")
                    }
                }
                json.has("bearer") ->
                    return "the hub answers with a bearer token, which a WebView cannot send; " +
                        "let the proxy forward its cookie"
                // Dev mode (`token: ""`) lets every request in.
            }
            cookies.flush()
            return null
        } catch (e: Exception) {
            return e.message ?: e.toString()
        } finally {
            conn.disconnect()
        }
    }

    private fun random(n: Int): String = ByteArray(n).also { SecureRandom().nextBytes(it) }.let(::b64)

    private fun b64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
