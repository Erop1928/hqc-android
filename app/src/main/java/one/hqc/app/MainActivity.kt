package one.hqc.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var hub: Hub
    private lateinit var signIn: SignIn
    private lateinit var incoming: Incoming
    private lateinit var web: HubWebView
    private lateinit var root: FrameLayout
    private val io = Executors.newCachedThreadPool()

    /** The page's file picker waiting for an answer: exactly one answer goes to it. */
    private var chooser: ValueCallback<Array<Uri>>? = null
    private var cameraUri: Uri? = null
    private var pageReady = false
    private val waiting = ArrayList<Incoming.Item>()
    private var pendingAudio: PermissionRequest? = null
    /** A sign-in is in the browser: back without its redirect, the app offers it again. */
    private var awaitingSignIn = false
    /** The WebView's user agent, read once on the main thread: the WebView may not be touched from another. */
    private var ua = ""
    /** Whether the page is dark, from its `theme-color`; null until it says. */
    private var pageDark: Boolean? = null

    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        // A photo goes through the editor first, as in Telegram; Cancel there drops it.
        val uri = cameraUri
        cameraUri = null
        if (ok && uri != null) {
            editingCamera = true
            edit.launch(Intent(this, EditorActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } else answer(emptyList())
    }
    private val takeVideo = registerForActivityResult(ActivityResultContracts.CaptureVideo()) { ok -> answerCamera(ok) }
    /** The media panel on screen, which takes the editor's answers. */
    private var sheet: MediaSheet? = null
    private var editing: Uri? = null
    private var editingCamera = false
    private val edit = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val result = if (r.resultCode == RESULT_OK) r.data?.data else null
        if (editingCamera) {
            editingCamera = false
            answer(listOfNotNull(result))
        } else {
            val original = editing
            editing = null
            if (original != null && r.resultCode == RESULT_OK) sheet?.edited(original, result)
        }
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> answer(uris) }
    private val systemChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        answer(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data)?.toList() ?: emptyList())
    }
    private val askMedia = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { showMediaSheet() }
    /** Notices are offered once a launch, and the device registered once a launch per hub. */
    private var noticesAsked = false
    private var registeredWith: String? = null
    private val askNotices = registerForActivityResult(ActivityResultContracts.RequestPermission()) { registerNotices() }
    private val askAudio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        pendingAudio?.let { if (granted) it.grant(it.resources) else it.deny() }
        pendingAudio = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        hub = Hub(this)
        signIn = SignIn(this)
        incoming = Incoming(this)
        if (savedInstanceState == null) incoming.clear()

        root = FrameLayout(this)
        web = HubWebView(this)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        // The page sits between the bars and above the keyboard; the keyboard's height is kept
        // for the media panel, which takes its place.
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            if (ime.bottom > bars.bottom) hub.keyboardHeight = ime.bottom - bars.bottom
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }
        setUpWeb()
        onBackPressedDispatcher.addCallback(this) {
            if (web.canGoBack()) web.goBack() else finish()
        }

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        if (!handle(intent) && savedInstanceState == null) open()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
        Push.shownSession = sessionOf(web.url)
        if (givePending && Agent.service != null) {
            givePending = false
            givePhone(giveCompose)
        }
        if (awaitingSignIn) {
            awaitingSignIn = false
            val origin = hub.origin ?: return
            AlertDialog.Builder(this)
                .setTitle(origin.substringAfter("://"))
                .setPositiveButton(R.string.sign_in) { _, _ -> startSignIn(origin) }
                .setNegativeButton(R.string.server_change) { _, _ -> askHub() }
                .setCancelable(false)
                .show()
        }
    }

    override fun onPause() {
        Push.shownSession = null
        web.onPause()
        CookieManager.getInstance().flush()
        super.onPause()
    }

    /** Loads the hub, or asks for its address first. */
    private fun open() {
        val origin = hub.origin
        if (origin == null) askHub() else {
            pageReady = false
            web.loadUrl(origin)
        }
    }

    private fun askHub() {
        val field = EditText(this).apply {
            setText(hub.origin ?: "https://")
            hint = getString(R.string.server_hint)
            setSingleLine()
            setSelection(text.length)
        }
        val box = FrameLayout(this).apply { setPadding(56, 16, 56, 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle(R.string.server_title)
            .setView(box)
            .setCancelable(hub.origin != null)
            .setPositiveButton(R.string.server_ok) { _, _ ->
                val o = Hub.normalize(field.text.toString())
                if (o == null) askHub() else {
                    hub.origin = o
                    open()
                }
            }
            .show()
    }

    /** An intent from outside: the sign-in's redirect, Share → hqc, the hub's change. True when it was one. */
    private fun handle(intent: Intent?): Boolean {
        intent ?: return false
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return false
                if (data.scheme != "hqc-app") return false
                awaitingSignIn = false
                io.execute {
                    val error = signIn.finish(data)
                    runOnUiThread {
                        if (error != null) Toast.makeText(this, getString(R.string.sign_in_failed, error), Toast.LENGTH_LONG).show()
                        open()
                    }
                }
                return true
            }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val uris = ArrayList<Uri>()
                if (intent.action == Intent.ACTION_SEND) {
                    @Suppress("DEPRECATION")
                    (intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))?.let(uris::add)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let(uris::addAll)
                }
                intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { if (it !in uris) uris.add(it) } }
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (uris.isNotEmpty()) insert(uris, intent.type) else if (text != null) insertText(text)
                if (!pageReady && web.url == null) open()
                return true
            }
            ACTION_OPEN_SESSION -> {
                val id = intent.getStringExtra(EXTRA_SESSION) ?: return false
                val origin = hub.origin ?: return false
                if (!id.matches(Regex("[A-Za-z0-9-]+"))) return false
                if (pageReady && web.url?.let(hub::owns) == true) {
                    web.evaluateJavascript("location.hash = '#/s/$id'", null)
                } else {
                    pageReady = false
                    web.loadUrl("$origin/#/s/$id")
                }
                return true
            }
            ACTION_CHANGE_HUB -> {
                if (web.url == null && hub.origin != null) open()
                askHub()
                return true
            }
        }
        return false
    }

    @Suppress("SetJavaScriptEnabled")
    private fun setUpWeb() {
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            userAgentString = "$userAgentString hqc-android/${BuildConfig.VERSION_NAME}"
            ua = userAgentString
        }
        web.setBackgroundColor(ContextCompat.getColor(this, R.color.page))
        web.addJavascriptInterface(Bridge(), "hqcAndroid")
        web.onQuoteMissed = { Toast.makeText(this, R.string.quote_missed, Toast.LENGTH_SHORT).show() }
        web.onContent = { uri, mime, release ->
            io.execute {
                val item = incoming.copy(uri, mime)
                release()
                if (item != null) runOnUiThread { deliver(listOf(item)) }
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                route(request.url.toString(), request.isForMainFrame)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (!hub.owns(url)) return null
                return incoming.serve(request.url.path ?: return null)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (!request.isForMainFrame || !hub.owns(request.url.toString())) return
                pageReady = false
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(hub.origin?.substringAfter("://"))
                    .setMessage(error.description)
                    .setPositiveButton(R.string.retry) { _, _ -> open() }
                    .setNegativeButton(R.string.server_change) { _, _ -> askHub() }
                    .setCancelable(false)
                    .show()
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) Push.shownSession = sessionOf(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!hub.owns(url)) return
                pageReady = true
                view.evaluateJavascript(THEME_WATCH, null)
                view.evaluateJavascript(OPEN_BUTTONS, null)
                view.evaluateJavascript(AGENT_MENU.replace("__LABEL__", org.json.JSONObject.quote(getString(R.string.agent_give))), null)
                offerNotices()
                if (waiting.isNotEmpty()) {
                    val items = ArrayList(waiting)
                    waiting.clear()
                    deliver(items)
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                chooser?.onReceiveValue(null)
                chooser = callback
                val types = params.acceptTypes.filter { it.isNotBlank() }
                val media = types.isEmpty() || types.all { it.startsWith("image/") || it.startsWith("video/") }
                if (media) openMediaSheet() else {
                    try {
                        systemChooser.launch(params.createIntent())
                    } catch (e: ActivityNotFoundException) {
                        answer(emptyList())
                    }
                }
                return true
            }

            // `window.open`: the client opens a blank window, then points it at an attachment's
            // link. That address goes where a link would, and the window is never shown.
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                val popup = WebView(this@MainActivity)
                var taken = false
                fun take(url: String?) {
                    if (taken || url == null || url == "about:blank" || url.isEmpty()) return
                    taken = true
                    route(url, true, popup = true)
                    popup.post { popup.destroy() }
                }
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        take(r.url.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView, url: String?, favicon: android.graphics.Bitmap?) = take(url)
                }
                (resultMsg.obj as WebView.WebViewTransport).webView = popup
                resultMsg.sendToTarget()
                return true
            }

            // The client's voice input asks for the microphone.
            override fun onPermissionRequest(request: PermissionRequest) {
                if (!request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) || !hub.owns(request.origin.toString().trimEnd('/'))) {
                    request.deny()
                    return
                }
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                } else {
                    pendingAudio = request
                    askAudio.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        web.setDownloadListener { url, _, disposition, mime, _ -> download(url, disposition, mime) }
    }

    /**
     * Where an address goes: the hub's pages stay in the WebView, the identity provider's sign-in
     * becomes the native sign-in, an attachment (`/artifacts/…`) is fetched and opened in the app
     * for its type when the client opens it in a window (Open) and saved into Downloads when the
     * page itself goes to it (Download), anything else opens in the browser. True when the WebView
     * must not load it.
     */
    private fun route(url: String, mainFrame: Boolean, popup: Boolean = false): Boolean {
        val uri = Uri.parse(url)
        val origin = hub.origin ?: return false
        if (!mainFrame) return false
        if (uri.scheme == "blob" || uri.scheme == "data") return false
        val path = uri.path.orEmpty()
        if (hub.owns(url)) {
            if (path.startsWith("/oauth2/") || path.startsWith("/cdn-cgi/access/")) return startSignIn(origin)
            if (path.startsWith("/artifacts/")) { if (popup) openFile(url) else download(url, null, null); return true }
            if (!popup) return false
            // A window the client opens on its own hub holds a file (an attachment's link).
            openFile(url)
            return true
        }
        val host = uri.host.orEmpty()
        if (host == "accounts.google.com" || host.endsWith(".cloudflareaccess.com")) return startSignIn(origin)
        if (path.startsWith("/artifacts/")) { if (popup) openFile(url) else download(url, null, null); return true }
        if (uri.scheme == "http" || uri.scheme == "https") openBrowser(uri) else {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (_: ActivityNotFoundException) {
            }
        }
        return true
    }

    private fun startSignIn(origin: String): Boolean {
        if (awaitingSignIn) return true
        awaitingSignIn = true
        try {
            signIn.start(origin)
        } catch (_: ActivityNotFoundException) {
            awaitingSignIn = false
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun openBrowser(uri: Uri) {
        try {
            CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, uri)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    // --- The page's file picker -------------------------------------------------------------

    private fun mediaAccess(): MediaSheet.Access {
        fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
        return when {
            Build.VERSION.SDK_INT >= 33 && has(Manifest.permission.READ_MEDIA_IMAGES) -> MediaSheet.Access.FULL
            Build.VERSION.SDK_INT < 33 && has(Manifest.permission.READ_EXTERNAL_STORAGE) -> MediaSheet.Access.FULL
            Build.VERSION.SDK_INT >= 34 && has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> MediaSheet.Access.PARTIAL
            else -> MediaSheet.Access.NONE
        }
    }

    private fun mediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** Asks for the gallery once, then shows the panel whatever the answer. */
    private fun openMediaSheet() {
        val prefs = getSharedPreferences("hub", MODE_PRIVATE)
        if (mediaAccess() == MediaSheet.Access.NONE && !prefs.getBoolean("asked-media", false)) {
            prefs.edit().putBoolean("asked-media", true).apply()
            askMedia.launch(mediaPermissions())
        } else showMediaSheet()
    }

    private fun showMediaSheet() {
        if (chooser == null) return
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(web.windowToken, 0)
        val keyboard = hub.keyboardHeight
        val min = (resources.displayMetrics.heightPixels * 0.42).toInt()
        val height = if (keyboard > 0) maxOf(keyboard, min) else min
        val dark = pageDark
        val themed = if (dark == null) this else androidx.appcompat.view.ContextThemeWrapper(this, R.style.Theme_Hqc).apply {
            val cfg = android.content.res.Configuration(this@MainActivity.resources.configuration)
            val night = if (dark) android.content.res.Configuration.UI_MODE_NIGHT_YES else android.content.res.Configuration.UI_MODE_NIGHT_NO
            cfg.uiMode = (cfg.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            applyOverrideConfiguration(cfg)
        }
        sheet = MediaSheet(themed, height, mediaAccess(), clipboardMedia() != null, dark, object : MediaSheet.Listener {
            override fun onPicked(uris: List<Uri>) = answer(uris)
            override fun onCamera(video: Boolean) = camera(video)
            override fun onFiles() = pickFiles.launch(arrayOf("*/*"))
            override fun onClipboard() = fromClipboard()
            override fun onAskAccess() = askMedia.launch(mediaPermissions())
            override fun onEdit(uri: Uri) {
                editing = uri
                edit.launch(Intent(this@MainActivity, EditorActivity::class.java).setData(uri))
            }
            override fun onCancel() = answer(emptyList())
            override fun onPhone() {
                answer(emptyList())
                givePhone(compose = true)
            }
        }, phone = sessionOf(web.url) != null).also { it.show() }
    }

    /** The one answer to the page's file picker; nothing picked is an answer too. */
    private fun answer(uris: List<Uri>) {
        sheet = null
        val cb = chooser ?: return
        chooser = null
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private fun camera(video: Boolean) {
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, (if (video) "VID_" else "IMG_") + System.currentTimeMillis() + if (video) ".mp4" else ".jpg")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        cameraUri = uri
        try {
            if (video) takeVideo.launch(uri) else takePhoto.launch(uri)
        } catch (_: ActivityNotFoundException) {
            answer(emptyList())
        }
    }

    private fun answerCamera(ok: Boolean) {
        val uri = cameraUri
        cameraUri = null
        answer(if (ok && uri != null) listOf(uri) else emptyList())
    }

    /** The clipboard's image or video, or any file it holds. */
    private fun clipboardMedia(): Uri? {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val desc = cm.primaryClipDescription ?: return null
        if (!desc.hasMimeType("image/*") && !desc.hasMimeType("video/*") && !desc.hasMimeType("application/*")) return null
        return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
    }

    private fun fromClipboard() {
        val uri = clipboardMedia() ?: return answer(emptyList())
        io.execute {
            val item = incoming.copy(uri)
            runOnUiThread { answer(if (item != null) listOf(incoming.contentUri(item)) else emptyList()) }
        }
    }

    // --- Files from outside, into the composer -----------------------------------------------

    private fun insert(uris: List<Uri>, type: String?) {
        Toast.makeText(this, getString(R.string.attaching, uris.size), Toast.LENGTH_SHORT).show()
        io.execute {
            val items = uris.mapNotNull { incoming.copy(it, type) }
            runOnUiThread { deliver(items) }
        }
    }

    private fun deliver(items: List<Incoming.Item>) {
        if (items.isEmpty()) return
        if (!pageReady) {
            waiting.addAll(items)
            return
        }
        web.evaluateJavascript(Incoming.script(items), null)
    }

    /** Shared text goes into the composer as typed text. */
    private fun insertText(text: String) {
        val js = """
            (() => {
              const t = ${org.json.JSONObject.quote(text)};
              const put = (el) => {
                const v = el.value ? el.value + '\n' + t : t;
                Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set.call(el, v);
                el.dispatchEvent(new Event('input', { bubbles: true }));
              };
              const el = document.querySelector('textarea.composer-input');
              if (el) return put(el);
              window.hqcAndroid && window.hqcAndroid.noComposer();
              const o = new MutationObserver(() => { const f = document.querySelector('textarea.composer-input'); if (f) { o.disconnect(); put(f); } });
              o.observe(document.body, { childList: true, subtree: true });
            })();
        """.trimIndent()
        if (pageReady) web.evaluateJavascript(js, null) else web.postDelayed({ insertText(text) }, 500)
    }

    // --- Files from the hub, out of the app -------------------------------------------------

    /** A download the client saves (`<a download>`, an attachment answer): fetched with the
     *  page's sign-in and written into Downloads under the name the hub gives it. */
    private fun download(url: String, disposition: String?, mime: String?) {
        val uri = Uri.parse(url)
        if (uri.scheme != "http" && uri.scheme != "https") return
        // The app's own Open on a file the client only downloads: the download it starts opens.
        if (System.currentTimeMillis() < openNextUntil) {
            openNextUntil = 0
            openFile(url)
            return
        }
        io.execute {
            try {
                fetch(url, disposition, mime) { name, type, input ->
                    runOnUiThread { Toast.makeText(this, getString(R.string.downloading, name), Toast.LENGTH_SHORT).show() }
                    val values = android.content.ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, type)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val item = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw Exception("Downloads refused the file")
                    try {
                        resolver.openOutputStream(item)!!.use { input.copyTo(it) }
                        resolver.update(item, android.content.ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    } catch (e: Exception) {
                        resolver.delete(item, null, null)
                        throw e
                    }
                    runOnUiThread { Toast.makeText(this, getString(R.string.saved_to_downloads, name), Toast.LENGTH_LONG).show() }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, getString(R.string.open_failed, e.message ?: e.toString()), Toast.LENGTH_LONG).show() }
            }
        }
    }

    /** Fetches [url] with the page's cookies on the calling (background) thread and hands its
     *  name, type and body to [use]. */
    private fun <T> fetch(url: String, disposition: String?, mime: String?, use: (String, String, java.io.InputStream) -> T): T {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.instanceFollowRedirects = true
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.setRequestProperty("User-Agent", ua)
            CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
            val status = conn.responseCode
            if (status !in 200..299) throw Exception("HTTP $status")
            val type = conn.contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: mime ?: "application/octet-stream"
            val name = fileName(conn.getHeaderField("Content-Disposition") ?: disposition, url, type)
            return conn.inputStream.use { use(name, type, it) }
        } finally {
            conn.disconnect()
        }
    }

    /** The name in `Content-Disposition` (`filename*=UTF-8''…` first), else a guess from the address. */
    private fun fileName(disposition: String?, url: String, type: String): String {
        if (disposition != null) {
            Regex("""filename\*=(?:UTF-8|utf-8)''([^;]+)""").find(disposition)?.let {
                return java.net.URLDecoder.decode(it.groupValues[1].trim(), "UTF-8").replace('/', '_')
            }
            Regex("""filename="?([^";]+)"?""").find(disposition)?.let { return it.groupValues[1].trim().replace('/', '_') }
        }
        return URLUtil.guessFileName(url, disposition, type)
    }

    /** An attachment the client opens: fetched with the page's cookies and opened in the app for
     *  its type (a PDF in the PDF viewer, a video in the player); an HTML page in the browser. */
    private fun openFile(url: String) {
        io.execute {
            try {
                val opened = fetch(url, null, null) { name, type, input ->
                    if (type == "text/html") return@fetch null
                    val dir = File(cacheDir, "open/${System.currentTimeMillis()}").apply { mkdirs() }
                    val file = File(dir, name)
                    file.outputStream().use { input.copyTo(it) }
                    val shown = type.takeIf { it != "application/octet-stream" }
                        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
                        ?: "*/*"
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(FileProvider.getUriForFile(this, "$packageName.files", file), shown)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                runOnUiThread {
                    if (opened == null) openBrowser(Uri.parse(url)) else try {
                        startActivity(Intent.createChooser(opened, getString(R.string.open_with)))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, getString(R.string.open_failed, e.message ?: e.toString()), Toast.LENGTH_LONG).show() }
            }
        }
    }

    /** What the page calls: `window.hqcAndroid`. */
    /** Until when the next download is an Open (the app's button, [OPEN_BUTTONS]). */
    @Volatile private var openNextUntil = 0L

    /** The owner turns the accessibility service on first; back in the app, the phone is given. */
    private var givePending = false
    private var giveCompose = false

    /**
     * Gives the phone to the session the chat shows: from the chat's menu ([AGENT_MENU]) the
     * message goes at once; from the attach panel ([compose]) it goes into the composer, where
     * the owner writes the task under it and sends both.
     */
    private fun givePhone(compose: Boolean = false) {
        val origin = hub.origin ?: return
        val session = sessionOf(web.url) ?: run {
            Toast.makeText(this, R.string.agent_no_session, Toast.LENGTH_LONG).show()
            return
        }
        if (Agent.service == null) {
            AlertDialog.Builder(this)
                .setTitle(R.string.agent_need_service)
                .setMessage(R.string.agent_need_service_text)
                .setPositiveButton(R.string.agent_open_settings) { _, _ ->
                    givePending = true
                    giveCompose = compose
                    startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        Agent.grant(this, origin, session, post = !compose) { ok, text ->
            if (compose) insertText(text + "\n")
            else Toast.makeText(this, if (ok) R.string.agent_given else R.string.agent_give_failed, Toast.LENGTH_LONG).show()
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun givePhone() {
            runOnUiThread { this@MainActivity.givePhone() }
        }

        /** The app's Open was pressed: the download the page starts next opens the file instead. */
        @JavascriptInterface
        fun openNext() {
            openNextUntil = System.currentTimeMillis() + 15_000
        }

        /** The page's `theme-color`: the colour of the bars behind the status and navigation icons. */
        @JavascriptInterface
        fun themeColor(css: String) {
            val c = runCatching { Color.parseColor(css.trim()) }.getOrNull() ?: return
            runOnUiThread {
                root.setBackgroundColor(c)
                val light = ColorUtils.calculateLuminance(c) > 0.5
                pageDark = !light
                WindowCompat.getInsetsController(window, root).apply {
                    isAppearanceLightStatusBars = light
                    isAppearanceLightNavigationBars = light
                }
            }
        }

        @JavascriptInterface
        fun noComposer() {
            runOnUiThread { Toast.makeText(this@MainActivity, R.string.no_composer, Toast.LENGTH_LONG).show() }
        }

        @JavascriptInterface
        fun changeHub() {
            runOnUiThread { askHub() }
        }
    }

    /** The session of a client address (`#/s/<id>`), if it shows one. */
    private fun sessionOf(url: String?): String? =
        url?.substringAfter('#', "")?.takeIf { it.startsWith("/s/") }?.removePrefix("/s/")?.substringBefore('/')?.substringBefore('?')?.ifEmpty { null }

    /** Asks once for notices (Android 13+) and registers the device with the hub. */
    private fun offerNotices() {
        if (!Push.available(this)) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!granted && !noticesAsked && Build.VERSION.SDK_INT >= 33) {
            noticesAsked = true
            askNotices.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else registerNotices()
    }

    private fun registerNotices() {
        val origin = hub.origin ?: return
        if (registeredWith == origin) return
        registeredWith = origin
        Push.channel(this)
        // Not signed in yet (the hub answers 401): the next page load tries again.
        Push.register(this, origin) { ok -> if (!ok) runOnUiThread { if (registeredWith == origin) registeredWith = null } }
    }

    companion object {
        const val ACTION_CHANGE_HUB = "one.hqc.app.CHANGE_HUB"
        const val ACTION_OPEN_SESSION = "one.hqc.app.OPEN_SESSION"
        const val EXTRA_SESSION = "session"

        /** Reports the page's `theme-color` now and on every change of it. */
        /** An Open button on every attachment the client only offers to download (a PDF, a video,
         *  an archive): the app opens any file in the app for its type, which a browser tab cannot.
         *  It presses the card's Download after telling the app to open what comes. */
        private val OPEN_BUTTONS = """
            (() => {
              if (window.__hqcOpenButtons) return;
              window.__hqcOpenButtons = true;
              const add = () => {
                for (const row of document.querySelectorAll('.card-attachment .attachment-buttons')) {
                  if (row.classList.contains('attachment-audio-row')) continue;
                  const buttons = [...row.querySelectorAll('button')];
                  if (buttons.some((b) => b.textContent.trim() === 'Open')) continue;
                  const download = buttons.find((b) => b.textContent.trim() === 'Download');
                  if (!download) continue;
                  const open = document.createElement('button');
                  open.type = 'button';
                  open.className = 'btn btn-small hqc-native-open';
                  open.textContent = 'Open';
                  open.addEventListener('click', () => { window.hqcAndroid.openNext(); download.click(); });
                  row.appendChild(open);
                }
              };
              add();
              let queued = false;
              new MutationObserver(() => {
                if (queued) return;
                queued = true;
                requestAnimationFrame(() => { queued = false; add(); });
              }).observe(document.body, { childList: true, subtree: true });
            })()
        """

        /** "Give the phone" in the menu of the chat's More (⋮): the agent of that session gets the
         *  phone ([Agent]). */
        private val AGENT_MENU = """
            (() => {
              if (window.__hqcAgentMenu) return;
              window.__hqcAgentMenu = true;
              const label = __LABEL__;
              const add = () => {
                for (const menu of document.querySelectorAll('.menu-box .menu[role="menu"]')) {
                  if (!menu.parentElement.querySelector(':scope > .btn-more')) continue;
                  if (menu.querySelector('.hqc-native-phone')) continue;
                  const item = document.createElement('button');
                  item.type = 'button';
                  item.setAttribute('role', 'menuitem');
                  item.className = 'menu-item hqc-native-phone';
                  item.textContent = label;
                  item.addEventListener('click', () => {
                    menu.parentElement.querySelector(':scope > .btn-more').click();
                    window.hqcAndroid.givePhone();
                  });
                  menu.appendChild(item);
                }
              };
              add();
              let queued = false;
              new MutationObserver(() => {
                if (queued) return;
                queued = true;
                requestAnimationFrame(() => { queued = false; add(); });
              }).observe(document.body, { childList: true, subtree: true });
            })()
        """

        private val THEME_WATCH = """
            (() => {
              if (window.__hqcThemeWatch) return;
              window.__hqcThemeWatch = true;
              const meta = () => document.querySelector('meta[name="theme-color"]');
              const send = () => { const m = meta(); if (m) window.hqcAndroid.themeColor(m.getAttribute('content') || ''); };
              send();
              const m = meta();
              if (m) new MutationObserver(send).observe(m, { attributes: true });
            })();
        """.trimIndent()
    }
}
