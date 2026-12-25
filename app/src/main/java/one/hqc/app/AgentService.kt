package one.hqc.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * The accessibility service that lets the agent the owner gave the phone to see the screen and
 * act on it ([Agent] carries the calls from phone-mcp), and shows the overlay with what it does
 * and the owner's Pause, Stop and message.
 */
class AgentService : AccessibilityService() {
    private val main = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { main.post(it) }
    private var overlay: AgentOverlay? = null

    /** The nodes of the latest phone_screen, by their number. */
    private var nodes: List<AccessibilityNodeInfo> = emptyList()

    /** Screenshot pixels per screen pixel of the latest phone_screen. */
    @Volatile private var scale = 1f

    @Volatile private var lastEvent = 0L

    override fun onServiceConnected() {
        Agent.service = this
        Agent.restore(this)
        overlay = AgentOverlay(this)
        Agent.onChange = { overlay?.update() }
        overlay?.update()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Agent.service = null
        overlay?.remove()
        overlay = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // The overlay's own changes are not the screen's.
        if (event?.packageName == packageName && overlay?.shown == true && event.className?.toString()?.startsWith("android.widget") == true &&
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && overlay?.changing == true) return
        lastEvent = SystemClock.uptimeMillis()
    }

    override fun onInterrupt() {}

    fun note(text: String) = main.post { overlay?.note(text) }

    /** Runs one call of phone-mcp, on [Agent]'s thread. */
    fun run(tool: String, args: JSONObject): Agent.Result {
        args.optString("note").takeIf { it.isNotBlank() }?.let { note(it) }
        if (tool in ACTING && !(tool == "phone_key" && args.optString("key") in LEAVING)) {
            guarded()?.let { return Agent.Result(refusal(it), error = true) }
        }
        return when (tool) {
            "phone_attach" -> attach()
            "phone_screen" -> screen(args.optBoolean("screenshot", true))
            "phone_tap" -> tap(args)
            "phone_type" -> type(args)
            "phone_scroll" -> scroll(args)
            "phone_swipe" -> swipe(args)
            "phone_key" -> key(args.optString("key"))
            "phone_apps" -> apps(args.optString("query"))
            "phone_open" -> open(args)
            "phone_say" -> { main.post { overlay?.say(args.optString("text")) }; Agent.Result("shown") }
            "phone_wait" -> waitChange(args.optLong("ms", 2000).coerceIn(100, 15_000))
            else -> Agent.Result("unknown tool $tool", error = true)
        }
    }

    private fun screenSize(): Rect {
        val wm = getSystemService(WINDOW_SERVICE) as android.view.WindowManager
        if (Build.VERSION.SDK_INT >= 30) return Rect(wm.currentWindowMetrics.bounds)
        val m = android.util.DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
        return Rect(0, 0, m.widthPixels, m.heightPixels)
    }

    /**
     * Why the agent may not act now, or null: hqc itself is on the screen, or the hub in a
     * browser. There it is signed in as the owner and could allow its own requests or switch its
     * session to allow everything, on its own or led by a text on some page.
     */
    private fun guarded(): String? {
        val host = Agent.origin?.let { Uri.parse(it).host }
        for (w in windows) {
            if (w.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY || w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val r = w.root ?: continue
            if (r.packageName == packageName) return "hqc is on the screen"
            if (host != null && w.type == AccessibilityWindowInfo.TYPE_APPLICATION && mentions(r, host, intArrayOf(0))) return "the hub ($host) is open on the screen"
        }
        return null
    }

    private fun mentions(n: AccessibilityNodeInfo, host: String, seen: IntArray): Boolean {
        if (++seen[0] > 800) return false
        if (n.text?.contains(host, ignoreCase = true) == true || n.contentDescription?.contains(host, ignoreCase = true) == true) return true
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            if (mentions(c, host, seen)) return true
        }
        return false
    }

    private fun refusal(why: String) =
        "Refused: $why. The agent never acts in hqc or on the hub; leave with phone_key home or back, or phone_open another app."

    /** The agent let the phone go (phone_release): what it says it did, for the owner. */
    fun released(summary: String) {
        val t = summary.trim().ifEmpty { getString(R.string.agent_released) }
        android.widget.Toast.makeText(this, t.take(300), android.widget.Toast.LENGTH_LONG).show()
    }

    private fun front(): String = rootInActiveWindow?.packageName?.toString() ?: "?"

    private fun attach(): Agent.Result {
        val s = screenSize()
        main.post { overlay?.note(getString(R.string.agent_attached)) }
        return Agent.Result("Attached. ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, screen ${s.width()}x${s.height()}, in front: ${front()}. Call phone_screen to look.")
    }

    // ---- looking ----

    private fun screen(withShot: Boolean): Agent.Result {
        val image = if (withShot) shot() else null
        val tree = tree()
        val warn = guarded()?.let { refusal(it).replaceFirst("Refused", "Actions are refused here") + "\n" } ?: ""
        return Agent.Result(warn + tree, image = image)
    }

    /** A JPEG of the screen without the overlay, 720 px wide, base64; sets [scale]. */
    private fun shot(): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val hidden = CountDownLatch(1)
        main.post { overlay?.hide(true); hidden.countDown() }
        hidden.await(1, TimeUnit.SECONDS)
        SystemClock.sleep(120)
        var out: String? = null
        val done = CountDownLatch(1)
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                runCatching {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    result.hardwareBuffer.close()
                    if (hw != null) {
                        val soft = hw.copy(Bitmap.Config.ARGB_8888, false)
                        hw.recycle()
                        val w = 720
                        scale = w.toFloat() / soft.width
                        val small = Bitmap.createScaledBitmap(soft, w, (soft.height * scale).toInt(), true)
                        soft.recycle()
                        val bytes = ByteArrayOutputStream()
                        small.compress(Bitmap.CompressFormat.JPEG, 60, bytes)
                        small.recycle()
                        out = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
                    }
                }
                done.countDown()
            }

            override fun onFailure(errorCode: Int) {
                done.countDown()
            }
        })
        done.await(5, TimeUnit.SECONDS)
        main.post { overlay?.hide(false) }
        return out
    }

    /** The windows' nodes worth acting on or reading, numbered, in screenshot pixels. */
    private fun tree(): String {
        if (scale == 1f) scale = 720f / screenSize().width()
        val list = ArrayList<AccessibilityNodeInfo>()
        val sb = StringBuilder()
        sb.append("In front: ").append(front()).append(". Screenshot pixels: ")
            .append((screenSize().width() * scale).toInt()).append('x').append((screenSize().height() * scale).toInt()).append('\n')
        val wins = windows.filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .sortedByDescending { it.layer }
        for (w in wins) {
            val root = w.root ?: continue
            val kind = when (w.type) {
                AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
                AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                else -> "app"
            }
            if (kind == "keyboard") {
                // Its keys are of no use: phone_type puts the text in the field.
                sb.append("== keyboard open (").append(root.packageName ?: "").append("): type with phone_type, or phone_key back to close it\n")
                continue
            }
            sb.append("== window ").append(kind).append(' ').append(root.packageName ?: "").append(w.title?.let { " \"$it\"" } ?: "").append('\n')
            walk(root, 0, list, sb)
            if (list.size >= 400 || sb.length > 40_000) { sb.append("… (cut)\n"); break }
        }
        nodes = list
        return sb.toString()
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, list: MutableList<AccessibilityNodeInfo>, sb: StringBuilder) {
        if (!n.isVisibleToUser) return
        val text = n.text?.toString()?.replace('\n', ' ')?.take(120)
        val desc = n.contentDescription?.toString()?.replace('\n', ' ')?.take(120)
        val hint = if (Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.take(60) else null
        val acts = buildList {
            if (n.isClickable) add("click")
            if (n.isLongClickable) add("long")
            if (n.isEditable) add("edit")
            if (n.isScrollable) add("scroll")
            if (n.isCheckable) add(if (n.isChecked) "checked" else "unchecked")
            if (n.isSelected) add("selected")
            if (n.isFocused) add("focused")
            if (!n.isEnabled) add("disabled")
        }
        val worth = !text.isNullOrBlank() || !desc.isNullOrBlank() || n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
        if (worth && list.size < 400) {
            val b = Rect().also { n.getBoundsInScreen(it) }
            list.add(n)
            sb.append("  ".repeat(depth.coerceAtMost(8)))
                .append('[').append(list.size - 1).append("] ")
                .append(n.className?.toString()?.substringAfterLast('.') ?: "View")
            if (!text.isNullOrBlank()) sb.append(" \"").append(text).append('"')
            if (!desc.isNullOrBlank() && desc != text) sb.append(" desc=\"").append(desc).append('"')
            if (!hint.isNullOrBlank() && hint != text) sb.append(" hint=\"").append(hint).append('"')
            n.viewIdResourceName?.substringAfter(":id/")?.let { sb.append(" id=").append(it) }
            sb.append(" (").append((b.left * scale).toInt()).append(',').append((b.top * scale).toInt())
                .append(' ').append((b.width() * scale).toInt()).append('x').append((b.height() * scale).toInt()).append(')')
            if (acts.isNotEmpty()) sb.append(' ').append(acts.joinToString(","))
            sb.append('\n')
        }
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, if (worth) depth + 1 else depth, list, sb)
        }
    }

    private fun node(args: JSONObject): AccessibilityNodeInfo? {
        if (!args.has("node")) return null
        val i = args.optInt("node", -1)
        val n = nodes.getOrNull(i) ?: throw IllegalArgumentException("no node $i: call phone_screen again")
        if (!n.refresh()) throw IllegalArgumentException("node $i is gone: call phone_screen again")
        return n
    }

    private fun center(n: AccessibilityNodeInfo): Pair<Float, Float> {
        val b = Rect().also { n.getBoundsInScreen(it) }
        return b.exactCenterX() to b.exactCenterY()
    }

    /** x/y in screenshot pixels to screen pixels. */
    private fun point(args: JSONObject, kx: String = "x", ky: String = "y"): Pair<Float, Float>? {
        if (!args.has(kx) || !args.has(ky)) return null
        return args.getDouble(kx).toFloat() / scale to args.getDouble(ky).toFloat() / scale
    }

    // ---- acting ----

    private fun tap(args: JSONObject): Agent.Result {
        val long = args.optBoolean("long")
        val n = node(args)
        if (n != null) {
            val action = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
            if ((if (long) n.isLongClickable else n.isClickable) && n.performAction(action)) return settled("tapped node ${args.optInt("node")}")
            val (x, y) = center(n)
            return gesture(x, y, x, y, if (long) 700 else 60, "tapped node ${args.optInt("node")} at its center")
        }
        val (x, y) = point(args) ?: return Agent.Result("give node, or x and y", error = true)
        return gesture(x, y, x, y, if (long) 700 else 60, "tapped")
    }

    private fun swipe(args: JSONObject): Agent.Result {
        val (x1, y1) = point(args, "x1", "y1") ?: return Agent.Result("give x1, y1, x2, y2", error = true)
        val (x2, y2) = point(args, "x2", "y2") ?: return Agent.Result("give x1, y1, x2, y2", error = true)
        return gesture(x1, y1, x2, y2, args.optLong("ms", 300).coerceIn(50, 5000), "swiped")
    }

    private fun gesture(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long, what: String): Agent.Result {
        val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val pass = CountDownLatch(1)
        main.post { overlay?.passTouches(true); pass.countDown() }
        pass.await(1, TimeUnit.SECONDS)
        var ok = false
        val done = CountDownLatch(1)
        main.post {
            val sent = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { ok = true; done.countDown() }
                override fun onCancelled(gestureDescription: GestureDescription?) { done.countDown() }
            }, main)
            if (!sent) done.countDown()
        }
        done.await(ms + 3000, TimeUnit.MILLISECONDS)
        main.post { overlay?.passTouches(false) }
        return if (ok) settled(what) else Agent.Result("the gesture was cancelled", error = true)
    }

    private fun type(args: JSONObject): Agent.Result {
        val n = node(args) ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return Agent.Result("no field is focused: give node (an editable one)", error = true)
        if (!n.isFocused) n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, args.optString("text")) }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return Agent.Result("the field did not take the text", error = true)
        if (args.optBoolean("enter") && Build.VERSION.SDK_INT >= 30) {
            n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return settled("typed")
    }

    private fun scroll(args: JSONObject): Agent.Result {
        val dir = args.optString("direction", "down")
        val n = node(args) ?: findScrollable()
        if (n != null) {
            val a = when (dir) {
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT
                "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
                else -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN
            }
            if (n.performAction(a.id)) return settled("scrolled $dir")
            val back = dir == "up" || dir == "left"
            if (n.performAction(if (back) AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD else AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return settled("scrolled $dir")
        }
        val r = if (n != null) Rect().also { n.getBoundsInScreen(it) } else screenSize()
        val cx = r.exactCenterX()
        val cy = r.exactCenterY()
        val dy = r.height() * 0.35f
        val dx = r.width() * 0.35f
        return when (dir) {
            "up" -> gesture(cx, cy - dy, cx, cy + dy, 400, "scrolled up")
            "left" -> gesture(cx - dx, cy, cx + dx, cy, 400, "scrolled left")
            "right" -> gesture(cx + dx, cy, cx - dx, cy, 400, "scrolled right")
            else -> gesture(cx, cy + dy, cx, cy - dy, 400, "scrolled down")
        }
    }

    private fun findScrollable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        fun visit(n: AccessibilityNodeInfo) {
            if (n.isScrollable && n.isVisibleToUser) {
                val b = Rect().also { n.getBoundsInScreen(it) }
                val a = b.width() * b.height()
                if (a > bestArea) { best = n; bestArea = a }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { visit(it) }
        }
        visit(root)
        return best
    }

    private fun key(k: String): Agent.Result {
        val a = when (k) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return Agent.Result("no key $k", error = true)
        }
        return if (performGlobalAction(a)) settled("pressed $k") else Agent.Result("the system refused $k", error = true)
    }

    private fun apps(query: String): Agent.Result {
        val q = query.trim().lowercase()
        val pm = packageManager
        val list = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .filter { q.isEmpty() || it.first.lowercase().contains(q) || it.second.lowercase().contains(q) }
            .sortedBy { it.first.lowercase() }
        if (list.isEmpty()) return Agent.Result("no app matches \"$query\"")
        return Agent.Result(list.joinToString("\n") { "${it.first} — ${it.second}" })
    }

    private fun open(args: JSONObject): Agent.Result {
        val pkg = args.optString("package").trim()
        val url = args.optString("url").trim()
        val intent = when {
            pkg.isNotEmpty() -> packageManager.getLaunchIntentForPackage(pkg) ?: return Agent.Result("no launchable app $pkg: see phone_apps", error = true)
            url.isNotEmpty() -> Intent(Intent.ACTION_VIEW, Uri.parse(url))
            else -> return Agent.Result("give package or url", error = true)
        }
        val target = intent.resolveActivity(packageManager)?.packageName
        val host = Agent.origin?.let { Uri.parse(it).host }
        if (pkg == packageName || target == packageName) return Agent.Result(refusal("that opens hqc"), error = true)
        if (host != null && url.isNotEmpty() && Uri.parse(url).host.equals(host, ignoreCase = true)) return Agent.Result(refusal("that opens the hub"), error = true)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { startActivity(intent); settled("opened ${pkg.ifEmpty { url }}", 1500) }
            .getOrElse { Agent.Result("could not open: ${it.message}", error = true) }
    }

    /** Waits for the screen to settle a little after an action. */
    private fun settled(what: String, ms: Long = 600): Agent.Result {
        SystemClock.sleep(ms)
        return Agent.Result("$what. In front: ${front()}. Call phone_screen to see the result.")
    }

    private fun waitChange(ms: Long): Agent.Result {
        val start = SystemClock.uptimeMillis()
        while (SystemClock.uptimeMillis() - start < ms) {
            SystemClock.sleep(150)
            if (lastEvent > start + 100) {
                SystemClock.sleep(400)
                return Agent.Result("the screen changed. In front: ${front()}.")
            }
        }
        return Agent.Result("no change in $ms ms. In front: ${front()}.")
    }

    companion object {
        /** The tools that change something on the phone. */
        private val ACTING = setOf("phone_tap", "phone_type", "phone_scroll", "phone_swipe", "phone_key", "phone_open")
        /** Keys that only leave the screen, allowed even over hqc. */
        private val LEAVING = setOf("back", "home")
    }
}
