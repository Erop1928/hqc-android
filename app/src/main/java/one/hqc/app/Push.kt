package one.hqc.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

/**
 * Notices from the hub over Firebase Cloud Messaging (SPEC §16): the app registers its FCM token
 * with the hub (`POST /api/push/fcm`) together with a key of its own; the hub seals every notice
 * with that key, so Google carries only ciphertext, and the app opens and shows it
 * ([NoticeService]).
 */
object Push {
    private const val TAG = "hqc-push"
    const val CHANNEL = "notices"
    private const val PREFS = "push"
    private val io = Executors.newSingleThreadExecutor()

    /** The session the app shows now, when it is in front: its notices are not shown. */
    @Volatile var shownSession: String? = null

    fun available(context: Context): Boolean = FirebaseApp.getApps(context).isNotEmpty()

    fun channel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.notices), NotificationManager.IMPORTANCE_HIGH).apply {
                description = context.getString(R.string.notices_about)
            },
        )
    }

    /** The device's 32-byte key for its notices, made once. */
    fun key(context: Context): ByteArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString("key", null)?.let { return Base64.decode(it, Base64.NO_WRAP) }
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit().putString("key", Base64.encodeToString(k, Base64.NO_WRAP)).apply()
        return k
    }

    /** Registers this device with the hub at [origin], as the signed-in user (the WebView's cookies). */
    /** [done] (on a background thread): whether the hub took it. */
    fun register(context: Context, origin: String, token: String? = null, done: (Boolean) -> Unit = {}) {
        if (!available(context)) return done(false)
        val app = context.applicationContext
        if (token != null) {
            send(app, origin, token, done)
            return
        }
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { send(app, origin, it, done) }
            .addOnFailureListener { Log.w(TAG, "no FCM token", it); done(false) }
    }

    private fun send(context: Context, origin: String, token: String, done: (Boolean) -> Unit) {
        val cookies = CookieManager.getInstance().getCookie(origin)
        val key = Base64.encodeToString(key(context), Base64.NO_WRAP)
        io.execute {
            runCatching {
                val c = URL("$origin/api/push/fcm").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 15_000
                c.readTimeout = 15_000
                c.instanceFollowRedirects = false
                c.setRequestProperty("Content-Type", "application/json")
                if (cookies != null) c.setRequestProperty("Cookie", cookies)
                c.outputStream.use { it.write(JSONObject().put("token", token).put("key", key).toString().toByteArray()) }
                val code = c.responseCode
                c.disconnect()
                Log.i(TAG, "registered with the hub: $code")
                code in 200..299
            }.onFailure { Log.w(TAG, "register", it) }.let { done(it.getOrDefault(false)) }
        }
    }

    /** Opens a sealed notice: `enc` is base64 of the 12-byte nonce and the AES-256-GCM ciphertext. */
    fun open(context: Context, enc: String): JSONObject? = runCatching {
        val boxed = Base64.decode(enc, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key(context), "AES"), GCMParameterSpec(128, boxed, 0, 12))
        JSONObject(String(cipher.doFinal(boxed, 12, boxed.size - 12), Charsets.UTF_8))
    }.getOrNull()
}
