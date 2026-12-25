package one.hqc.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The phone given to an agent: one session at a time, through phone-mcp on the hub's host
 * (`wss://<hub>/phone/ws`, behind the hub's own sign-in). The grant, the pause and the link live
 * here; [AgentService] does the actions and shows the overlay.
 */
object Agent {
    private const val TAG = "hqc-agent"
    private val main = Handler(Looper.getMainLooper())
    /** The calls of phone-mcp, one at a time. */
    private val io = Executors.newSingleThreadExecutor()
    /** The owner's requests to the hub (Stop, a message): never behind a call that waits. */
    private val net = Executors.newCachedThreadPool()
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** The session the phone is given to, and the hub it is on. */
    @Volatile var session: String? = null; private set
    @Volatile var origin: String? = null; private set
    @Volatile private var code: String? = null

    /** The owner paused the agent on the phone: every action is refused. */
    @Volatile var paused = false; private set

    @Volatile var connected = false; private set
    private var ws: WebSocket? = null
    private var retry = 0L

    /** Runs a call of phone-mcp and answers it; set by the service while it is bound. */
    @Volatile var service: AgentService? = null

    val granted get() = session != null

    /** What the overlay shows changed. */
    var onChange: () -> Unit = {}

    private fun changed() = main.post { onChange() }

    /**
     * Gives the phone to [sessionId] on [hubOrigin]: a new one-time code, sent to phone-mcp, and
     * the message with it for the session's agent, which takes the phone with it. [post]: the app
     * sends the message itself; else [done] gets its text for the composer, where the owner adds
     * the task and sends it.
     */
    fun grant(context: Context, hubOrigin: String, sessionId: String, post: Boolean = true, done: (Boolean, String) -> Unit) {
        val c = (0 until 6).map { SecureRandom().nextInt(10) }.joinToString("")
        session = sessionId
        origin = hubOrigin
        code = c
        paused = false
        context.getSharedPreferences("agent", Context.MODE_PRIVATE).edit()
            .putString("session", sessionId).putString("origin", hubOrigin).putString("code", c).apply()
        val sent = ws
        if (sent != null && connected) sendGrant(sent) else connect()
        val text = context.getString(R.string.agent_grant_message, c)
        if (post) {
            post(hubOrigin, "/api/sessions/$sessionId/input",
                JSONObject().put("text", text).put("artifact_ids", org.json.JSONArray()).put("client_op_id", UUID.randomUUID().toString())) { ok ->
                main.post { done(ok, text) }
            }
        } else {
            done(true, text)
        }
        changed()
    }

    private fun sendGrant(socket: WebSocket) {
        val s = session ?: return
        val c = code ?: return
        socket.send(JSONObject().put("type", "grant").put("session_id", s).put("code", c).toString())
    }

    /** Takes the phone back. */
    fun revoke(context: Context) {
        ws?.send(JSONObject().put("type", "revoke").toString())
        session = null
        code = null
        paused = false
        context.getSharedPreferences("agent", Context.MODE_PRIVATE).edit().clear().apply()
        ws?.close(1000, "revoked")
        ws = null
        connected = false
        changed()
    }

    /** A grant kept from before the app's process ended: the link comes up again. */
    fun restore(context: Context) {
        if (granted) return
        val p = context.getSharedPreferences("agent", Context.MODE_PRIVATE)
        val s = p.getString("session", null) ?: return
        session = s
        origin = p.getString("origin", null)
        code = p.getString("code", null)
        connect()
        changed()
    }

    fun pause(on: Boolean) {
        paused = on
        changed()
    }

    /** Stops the agent's turn (the chat's Stop) and pauses the phone. */
    fun stop() {
        paused = true
        val s = session ?: return
        val o = origin ?: return
        post(o, "/api/sessions/$s/stop", JSONObject()) {}
        changed()
    }

    /** The owner's message to the agent, typed on the overlay. */
    fun send(text: String, done: (Boolean) -> Unit) {
        val s = session ?: return done(false)
        val o = origin ?: return done(false)
        paused = false
        post(o, "/api/sessions/$s/input",
            JSONObject().put("text", text).put("artifact_ids", org.json.JSONArray()).put("client_op_id", UUID.randomUUID().toString())) { ok ->
            main.post { done(ok) }
        }
        changed()
    }

    private fun connect() {
        val o = origin ?: return
        if (ws != null) return
        val url = o.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/phone/ws"
        val cookies = android.webkit.CookieManager.getInstance().getCookie(o)
        val req = Request.Builder().url(url).apply { if (cookies != null) header("Cookie", cookies) }.build()
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                retry = 0
                connected = true
                webSocket.send(JSONObject().put("type", "hello").put("info", JSONObject()
                    .put("model", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
                    .put("android", android.os.Build.VERSION.RELEASE)).toString())
                sendGrant(webSocket)
                Log.i(TAG, "linked")
                changed()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                if (m.optString("type") != "call") return
                val id = m.optString("id")
                val tool = m.optString("tool")
                val args = m.optJSONObject("args") ?: JSONObject()
                io.execute {
                    val r = runCatching { call(tool, args) }.getOrElse { Result("${it.javaClass.simpleName}: ${it.message}", error = true) }
                    val out = JSONObject().put("type", "result").put("id", id).put("text", r.text).put("error", r.error)
                    if (r.image != null) out.put("image", r.image)
                    webSocket.send(out.toString())
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, reason)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                lost(webSocket, "${response?.code ?: ""} ${t.message}")
        })
    }

    private fun lost(socket: WebSocket, why: String) {
        Log.w(TAG, "link lost: $why")
        if (ws !== socket) return
        ws = null
        connected = false
        changed()
        if (!granted) return
        retry = (retry * 2).coerceIn(2_000, 60_000)
        main.postDelayed({ if (granted && ws == null) connect() }, retry)
    }

    class Result(val text: String, val error: Boolean = false, val image: String? = null)

    private fun call(tool: String, args: JSONObject): Result {
        if (tool == "phone_release") {
            main.post { service?.let { sv -> sv.released(args.optString("summary")); revoke(sv) } }
            return Result("Released: the phone is the owner's again.")
        }
        val s = service ?: return Result("The phone's accessibility service is off: ask the owner to turn on hqc in Settings → Accessibility.", error = true)
        if (paused && tool != "phone_say" && tool != "phone_attach") {
            return Result("Paused by the owner on the phone. Wait for their message; do not retry.", error = true)
        }
        return s.run(tool, args)
    }

    /** A POST to the hub as the signed-in user (the WebView's cookies). */
    fun post(o: String, path: String, body: JSONObject, done: (Boolean) -> Unit) {
        val cookies = android.webkit.CookieManager.getInstance().getCookie(o)
        net.execute {
            val ok = runCatching {
                val c = URL("$o$path").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 15_000
                c.readTimeout = 15_000
                c.instanceFollowRedirects = false
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("Origin", o)
                if (cookies != null) c.setRequestProperty("Cookie", cookies)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                c.disconnect()
                code in 200..299
            }.onFailure { Log.w(TAG, "POST $path", it) }.getOrDefault(false)
            done(ok)
        }
    }

    /** A GET of the hub's JSON as the signed-in user. */
    fun get(o: String, path: String): JSONObject? = runCatching {
        val c = URL("$o$path").openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        c.instanceFollowRedirects = false
        android.webkit.CookieManager.getInstance().getCookie(o)?.let { c.setRequestProperty("Cookie", it) }
        val body = if (c.responseCode in 200..299) c.inputStream.bufferedReader().readText() else null
        c.disconnect()
        body?.let { JSONObject(it) }
    }.getOrNull()
}
