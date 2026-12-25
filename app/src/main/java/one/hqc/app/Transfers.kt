package one.hqc.app

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * The files the app fetches with the page's sign-in: Download into Downloads, Open into the
 * cache and then the app for its type. Each shows at once, on a strip over the page and in a
 * notification, what it is doing: preparing, the share done, the size, the speed, and Cancel.
 */
class Transfers(private val activity: Activity, private val root: FrameLayout, private val ua: () -> String) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private val nm = NotificationManagerCompat.from(activity)
    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()

    private class Job(val id: Int, val open: Boolean) {
        @Volatile var name = ""
        @Volatile var done = 0L
        @Volatile var total = -1L
        @Volatile var speed = 0.0
        @Volatile var cancelled = false
        @Volatile var conn: HttpURLConnection? = null
    }

    private val jobs = ConcurrentHashMap<Int, Job>()
    private var nextId = 1
    /** A press of Download or Open the page has not turned into a link yet. */
    private var preparing: Runnable? = null

    // ---- the strip over the page ----

    private val title = TextView(activity).apply {
        setTextColor(Color.WHITE); textSize = 14f; maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    private val detail = TextView(activity).apply { setTextColor(0xCCFFFFFF.toInt()); textSize = 12f; maxLines = 1 }
    private val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
    private val cancel = ImageButton(activity).apply {
        setImageResource(R.drawable.ic_close)
        setColorFilter(Color.WHITE)
        background = null
        contentDescription = activity.getString(android.R.string.cancel)
        setOnClickListener { jobs.values.lastOrNull()?.let { cancel(it) } }
    }
    private val strip = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(0xF0202124.toInt()) }
        elevation = dp(6).toFloat()
        setPadding(dp(14), dp(8), dp(4), dp(8))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(detail)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply { topMargin = dp(4) })
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(cancel, LinearLayout.LayoutParams(dp(40), dp(40)))
        visibility = View.GONE
    }

    init {
        root.addView(strip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(12), 0, dp(12), dp(84))
        })
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            activity.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, activity.getString(R.string.transfers), NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    /** Download or Open was pressed: the strip shows it until the link comes (or 20 s pass). */
    fun pressed(open: Boolean) = main.post {
        preparing?.let { main.removeCallbacks(it) }
        if (jobs.isEmpty()) {
            title.text = activity.getString(if (open) R.string.transfer_preparing_open else R.string.transfer_preparing)
            detail.text = activity.getString(R.string.transfer_asking_hub)
            bar.isIndeterminate = true
            cancel.visibility = View.GONE
            strip.visibility = View.VISIBLE
        }
        preparing = Runnable { preparing = null; if (jobs.isEmpty()) strip.visibility = View.GONE }.also { main.postDelayed(it, 20_000) }
    }

    /** Saves [url] into Downloads. */
    fun save(url: String, disposition: String?, mime: String?) = start(false, url, disposition, mime)

    /** Opens [url] in the app for its type (once fetched, from the cache the next time). */
    fun open(url: String) = start(true, url, null, null)

    private fun start(open: Boolean, url: String, disposition: String?, mime: String?) {
        preparing?.let { main.removeCallbacks(it); preparing = null }
        val job = Job(nextId++, open)
        job.name = URLUtil.guessFileName(url, disposition, mime)
        if (open) cached(url)?.let { file -> strip.visibility = if (jobs.isEmpty()) View.GONE else strip.visibility; launch(file, typeOf(file, null)); return }
        jobs[job.id] = job
        show()
        io.execute { run(job, url, disposition, mime) }
    }

    private fun run(job: Job, url: String, disposition: String?, mime: String?) {
        var savedUri: Uri? = null
        var openFile: File? = null
        var type = mime ?: "application/octet-stream"
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            job.conn = conn
            try {
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 20_000
                conn.readTimeout = 60_000
                conn.setRequestProperty("User-Agent", ua())
                CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
                val status = conn.responseCode
                if (status !in 200..299) throw Exception("HTTP $status")
                type = conn.contentType?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: type
                job.name = fileName(conn.getHeaderField("Content-Disposition") ?: disposition, url, type)
                job.total = conn.contentLengthLong
                if (job.open && type == "text/html") {
                    main.post { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    return
                }
                if (job.open) {
                    val file = File(cacheDir(url), job.name)
                    val part = File(file.path + ".part")
                    part.outputStream().use { copy(job, conn.inputStream, it) }
                    if (!part.renameTo(file)) throw Exception("the cache refused the file")
                    openFile = file
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, job.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, type)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val resolver = activity.contentResolver
                    val item = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw Exception("Downloads refused the file")
                    try {
                        resolver.openOutputStream(item)!!.use { copy(job, conn.inputStream, it) }
                        resolver.update(item, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                        savedUri = item
                    } catch (e: Exception) {
                        resolver.delete(item, null, null)
                        throw e
                    }
                }
            } finally {
                conn.disconnect()
            }
            val f = openFile
            val u = savedUri
            main.post {
                finish(job)
                if (f != null) launch(f, typeOf(f, type))
                if (u != null) saved(job, u, type)
            }
        } catch (e: Exception) {
            main.post {
                finish(job)
                if (!job.cancelled) {
                    Toast.makeText(activity, activity.getString(R.string.open_failed, e.message ?: e.toString()), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun copy(job: Job, input: java.io.InputStream, out: java.io.OutputStream) {
        val buf = ByteArray(64 * 1024)
        var lastAt = SystemClock.elapsedRealtime()
        var lastBytes = 0L
        var shownAt = 0L
        while (true) {
            if (job.cancelled) throw Exception("cancelled")
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            job.done += n
            val now = SystemClock.elapsedRealtime()
            if (now - lastAt >= 500) {
                val s = (job.done - lastBytes) * 1000.0 / (now - lastAt)
                job.speed = if (job.speed == 0.0) s else job.speed * 0.6 + s * 0.4
                lastAt = now
                lastBytes = job.done
            }
            if (now - shownAt >= 300) { shownAt = now; main.post { show() } }
        }
    }

    private fun cancel(job: Job) {
        job.cancelled = true
        io.execute { runCatching { job.conn?.disconnect() } }
        finish(job)
    }

    private fun finish(job: Job) {
        jobs.remove(job.id)
        nm.cancel(TAG, job.id)
        show()
    }

    /** The strip and the notifications from the jobs now. */
    private fun show() {
        val list = jobs.values.sortedBy { it.id }
        val job = list.lastOrNull()
        if (job == null) {
            if (preparing == null) strip.visibility = View.GONE
            return
        }
        strip.visibility = View.VISIBLE
        cancel.visibility = View.VISIBLE
        title.text = activity.getString(if (job.open) R.string.transfer_opening else R.string.transfer_downloading, job.name) +
            if (list.size > 1) " · " + activity.getString(R.string.transfer_more, list.size - 1) else ""
        detail.text = line(job)
        bar.isIndeterminate = job.total <= 0
        if (job.total > 0) bar.progress = (job.done * 1000 / job.total).toInt()
        for (j in list) notify(j)
    }

    private fun line(job: Job): String {
        val parts = ArrayList<String>()
        if (job.total > 0) {
            parts.add("${job.done * 100 / job.total}%")
            parts.add(activity.getString(R.string.transfer_of, size(job.done), size(job.total)))
        } else {
            parts.add(if (job.done > 0) size(job.done) else activity.getString(R.string.transfer_connecting))
        }
        if (job.speed > 0) {
            parts.add(size(job.speed.toLong()) + activity.getString(R.string.transfer_per_second))
            if (job.total > 0) {
                val left = ((job.total - job.done) / job.speed).toLong()
                if (left > 1) parts.add(activity.getString(R.string.transfer_left, if (left >= 60) "${left / 60}:${"%02d".format(left % 60)}" else "${left} s"))
            }
        }
        return parts.joinToString(" · ")
    }

    private fun size(b: Long): String = android.text.format.Formatter.formatShortFileSize(activity, b)

    private fun canNotify() = android.os.Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @android.annotation.SuppressLint("MissingPermission")
    private fun notify(job: Job) {
        if (!canNotify()) return
        val b = NotificationCompat.Builder(activity, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(job.name)
            .setContentText(line(job))
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setProgress(1000, if (job.total > 0) (job.done * 1000 / job.total).toInt() else 0, job.total <= 0)
        nm.notify(TAG, job.id, b.build())
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun saved(job: Job, uri: Uri, type: String) {
        Toast.makeText(activity, activity.getString(R.string.saved_to_downloads, job.name), Toast.LENGTH_SHORT).show()
        if (!canNotify()) return
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(activity, job.id, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(TAG, job.id, NotificationCompat.Builder(activity, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(job.name)
            .setContentText(activity.getString(R.string.transfer_saved, size(job.done)))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build())
    }

    private fun launch(file: File, type: String) {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileProvider.getUriForFile(activity, "${activity.packageName}.files", file), type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.open_with)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun typeOf(file: File, type: String?) = type?.takeIf { it != "application/octet-stream" }
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
        ?: "*/*"

    /** The cache of opened files, by the link's path: a signed link changes, the file does not. */
    private fun cacheDir(url: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest((Uri.parse(url).host + Uri.parse(url).path).toByteArray())
            .take(12).joinToString("") { "%02x".format(it) }
        return File(activity.cacheDir, "open/$key").apply { mkdirs() }
    }

    private fun cached(url: String): File? = cacheDir(url).listFiles()?.firstOrNull { !it.name.endsWith(".part") && it.length() > 0 }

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

    companion object {
        private const val CHANNEL = "transfers"
        private const val TAG = "transfer"

        /** Download and Open of the page: a press shows at once, and a download link goes to the
         *  app straight away instead of through the WebView's own request first. */
        val SCRIPT = """
            (() => {
              if (window.__hqcTransfers) return;
              window.__hqcTransfers = true;
              document.addEventListener('click', (e) => {
                const b = e.target instanceof Element && e.target.closest('button');
                if (!b) return;
                const t = b.textContent.trim();
                if (b.classList.contains('hqc-native-open')) window.hqcAndroid.transferPressed(true);
                else if (t === 'Download' || b.title === 'Download') window.hqcAndroid.transferPressed(false);
              }, true);
              const click = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function () {
                if (this.hasAttribute('download') && /^https?:/.test(this.href)) {
                  window.hqcAndroid.download(this.href);
                  return;
                }
                return click.call(this);
              };
            })();
        """.trimIndent()
    }
}
