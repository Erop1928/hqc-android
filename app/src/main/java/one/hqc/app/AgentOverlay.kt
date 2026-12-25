package one.hqc.app

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The card over every app while the phone is given to an agent: what it does (its notes), what
 * it says (phone_say, else its latest message in the chat), Pause, Stop, Take back, and a field
 * whose first letter stops the agent and whose text goes to the session as the owner's message.
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class AgentOverlay(private val service: AgentService) {
    private val wm = service.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), service.resources.displayMetrics).toInt()

    var shown = false; private set
    @Volatile var changing = false; private set

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP
        y = dp(36)
    }

    private val dot = View(service).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.GREEN) }
    }
    private val status = TextView(service).apply {
        setTextColor(Color.WHITE)
        textSize = 13f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val body = TextView(service).apply {
        setTextColor(0xFFE6E6E6.toInt())
        textSize = 14f
        maxLines = 6
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, dp(4), 0, dp(4))
    }
    private fun button(icon: Int, label: Int, click: () -> Unit) = ImageButton(service).apply {
        setImageResource(icon)
        setColorFilter(Color.WHITE)
        background = null
        contentDescription = service.getString(label)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setOnClickListener { click() }
    }
    private val pause = button(R.drawable.ic_pause, R.string.agent_pause) { Agent.pause(!Agent.paused) }
    private val stop = button(R.drawable.ic_stop, R.string.agent_stop) { Agent.stop() }
    private val fold = button(R.drawable.ic_fold, R.string.agent_fold) { setFolded(true) }
    private val revoke = button(R.drawable.ic_close, R.string.agent_revoke) { Agent.revoke(service) }
    private val input = EditText(service).apply {
        hint = service.getString(R.string.agent_type_hint)
        setHintTextColor(0x99FFFFFF.toInt())
        setTextColor(Color.WHITE)
        textSize = 14f
        maxLines = 3
        imeOptions = EditorInfo.IME_ACTION_SEND
        // One line for the keyboard, so its Enter is Send; a long text still wraps.
        inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_CAP_SENTENCES
        setHorizontallyScrolling(false)
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0x33FFFFFF) }
        setPadding(dp(10), dp(6), dp(10), dp(6))
    }
    private val send = button(R.drawable.ic_send, R.string.agent_send) { submit() }

    private val card: LinearLayout = LinearLayout(service).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xE6202124.toInt()) }
        setPadding(dp(12), dp(6), dp(6), dp(8))
        elevation = dp(6).toFloat()
        val head = LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(8) })
            addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(pause); addView(stop); addView(fold); addView(revoke)
        }
        addView(head)
        addView(body)
        addView(LinearLayout(service).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(send)
        })
        // Dragging the card by its head moves it up or down.
        var startY = 0f
        var startParam = 0
        head.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startY = e.rawY; startParam = params.y; false }
                MotionEvent.ACTION_MOVE -> {
                    params.y = (startParam + (e.rawY - startY)).toInt().coerceAtLeast(0)
                    if (shown) wm.updateViewLayout(root, params)
                    true
                }
                else -> false
            }
        }
    }
    /** The card folded: a small round button at the screen's edge; a tap unfolds it. */
    private val bubbleRing = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xE6202124.toInt()); setStroke(dp(3), Color.GREEN) }
    private val bubble: ImageButton = ImageButton(service).apply {
        setImageResource(R.drawable.ic_phone)
        setColorFilter(Color.WHITE)
        background = bubbleRing
        elevation = dp(6).toFloat()
        contentDescription = service.getString(R.string.agent_unfold)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        var startY = 0f
        var startParam = 0
        var moved = false
        setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { startY = e.rawY; startParam = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (Math.abs(e.rawY - startY) > dp(6)) moved = true
                    if (moved) {
                        params.y = (startParam + (e.rawY - startY)).toInt().coerceAtLeast(0)
                        if (shown) wm.updateViewLayout(root, params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) setFolded(false)
            }
            true
        }
    }
    private val root: LinearLayout = LinearLayout(service).apply {
        setPadding(dp(8), 0, dp(8), 0)
        addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(bubble, LinearLayout.LayoutParams(dp(48), dp(48)))
    }

    private val prefs = service.getSharedPreferences("agent_overlay", android.content.Context.MODE_PRIVATE)
    private var folded = prefs.getBoolean("folded", false)
    private var drafting = false
    private var noteText = ""
    private var sayText = ""
    private var sayAt = 0L
    private var lastSeq = -1L
    private var polling = false

    init {
        // A touch outside the card gives the keys back to the app (Back, its own fields).
        root.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) focusable(false)
            false
        }
        input.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) focusable(true)
            false
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // The owner's first letter of a message stops the agent's turn, paused or not:
                // they are about to say something.
                if (s.isNullOrEmpty()) drafting = false
                else if (!drafting) { drafting = true; Agent.stop() }
            }
        })
        input.setOnEditorActionListener { _, id, e ->
            if (id == EditorInfo.IME_ACTION_SEND || e?.keyCode == android.view.KeyEvent.KEYCODE_ENTER) { submit(); true } else false
        }
    }

    private fun submit() {
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        input.setText("")
        drafting = false
        focusable(false)
        sayText = service.getString(R.string.agent_you, t)
        sayAt = System.currentTimeMillis()
        Agent.send(t) { ok -> if (!ok) note(service.getString(R.string.agent_send_failed)) }
        update()
    }

    private fun focusable(on: Boolean) {
        val now = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
        if (now == on) return
        params.flags = if (on) params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        else params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (shown) wm.updateViewLayout(root, params)
        val imm = service.getSystemService(InputMethodManager::class.java)
        if (on) { input.requestFocus(); imm.showSoftInput(input, 0) } else imm.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun setFolded(on: Boolean) {
        if (folded == on) return
        folded = on
        prefs.edit().putBoolean("folded", on).apply()
        if (on) focusable(false)
        layout()
    }

    private fun layout() {
        card.visibility = if (folded) View.GONE else View.VISIBLE
        bubble.visibility = if (folded) View.VISIBLE else View.GONE
        body.visibility = if (body.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        val w = if (folded) WindowManager.LayoutParams.WRAP_CONTENT else WindowManager.LayoutParams.MATCH_PARENT
        val g = if (folded) Gravity.TOP or Gravity.END else Gravity.TOP
        if (params.width != w || params.gravity != g) {
            params.width = w
            params.gravity = g
            if (shown) wm.updateViewLayout(root, params)
        }
    }

    /** Shows, hides and refreshes the card from [Agent]'s state. */
    fun update() {
        changing = true
        if (Agent.granted && !shown) {
            wm.addView(root, params)
            shown = true
            startPolling()
        } else if (!Agent.granted && shown) {
            remove()
            changing = false
            return
        }
        if (!shown) { changing = false; return }
        val (color, state) = when {
            !Agent.connected -> 0xFFFFA000.toInt() to service.getString(R.string.agent_offline)
            Agent.paused -> 0xFFFF5252.toInt() to service.getString(R.string.agent_paused)
            else -> 0xFF4CAF50.toInt() to service.getString(R.string.agent_running)
        }
        (dot.background as GradientDrawable).setColor(color)
        bubbleRing.setStroke(dp(3), color)
        status.text = if (noteText.isNotEmpty() && Agent.connected) "$state · $noteText" else state
        pause.setImageResource(if (Agent.paused) R.drawable.ic_play else R.drawable.ic_pause)
        pause.contentDescription = service.getString(if (Agent.paused) R.string.agent_resume else R.string.agent_pause)
        body.text = sayText
        layout()
        main.postDelayed({ changing = false }, 300)
    }

    fun note(text: String) { noteText = text.take(120); update() }

    /** What the agent wants read on the phone: the card unfolds for it. */
    fun say(text: String) { sayText = text.take(600); sayAt = System.currentTimeMillis(); setFolded(false); update() }

    /** Out of the screenshot. */
    fun hide(on: Boolean) { root.visibility = if (on) View.INVISIBLE else View.VISIBLE }

    /** Lets an injected gesture through to the app under the card. */
    fun passTouches(on: Boolean) {
        params.flags = if (on) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        if (shown) wm.updateViewLayout(root, params)
    }

    fun remove() {
        if (shown) runCatching { wm.removeView(root) }
        shown = false
        polling = false
        lastSeq = -1
        noteText = ""
        sayText = ""
    }

    /** The agent's latest message in the chat, when it is newer than what phone_say showed. */
    private fun startPolling() {
        if (polling) return
        polling = true
        val tick = object : Runnable {
            override fun run() {
                if (!polling || !Agent.granted) { polling = false; return }
                val s = Agent.session
                val o = Agent.origin
                if (s != null && o != null) io.execute {
                    val after = if (lastSeq < 0) Long.MAX_VALUE / 2 else lastSeq
                    val r = Agent.get(o, "/api/sessions/$s/events?after_seq=$after&limit=100")
                    if (r != null) main.post { took(r) }
                }
                main.postDelayed(this, 4000)
            }
        }
        main.post(tick)
    }

    private fun took(r: JSONObject) {
        if (lastSeq < 0) {
            lastSeq = r.optLong("last_seq", 0)
            return
        }
        val events = r.optJSONArray("events") ?: return
        var text: String? = null
        var asks = false
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            lastSeq = maxOf(lastSeq, e.optLong("seq"))
            val p = e.optJSONObject("payload") ?: e
            when (e.optString("type")) {
                "agent.message" -> p.optString("text").takeIf { it.isNotBlank() }?.let { text = it }
                "clarify.request" -> { text = service.getString(R.string.agent_asks); asks = true }
            }
        }
        val t = text ?: return
        if (asks) setFolded(false)
        // A phone_say of the last few seconds stays: it is what the agent wants read on the phone.
        if (System.currentTimeMillis() - sayAt < 8000) return
        sayText = t.replace(Regex("[*_`#>]+"), "").trim().take(600)
        update()
    }
}
