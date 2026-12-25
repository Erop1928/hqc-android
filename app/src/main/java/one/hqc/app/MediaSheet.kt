package one.hqc.app

import android.content.ContentUris
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import java.util.concurrent.Executors

/**
 * The media panel, as in Telegram: a sheet the height of the keyboard with the phone's recent
 * photos and videos behind a camera tile. A tap on a photo opens it in the editor, a tap on its
 * circle picks it (the number shows the order); Attach hands the picked ones over, edited where
 * they were. The row below takes a photo or a video, the clipboard's image or any file.
 */
class MediaSheet(
    /** The activity, or a wrapper of it in the page's light or dark theme. */
    private val activity: Context,
    private val height: Int,
    private val access: Access,
    private val clipboardHasMedia: Boolean,
    /** The page's darkness, which the panel follows rather than the system's. */
    private val dark: Boolean?,
    private val listener: Listener,
    /** The chat shows a session: the row offers to give the phone to its agent. */
    private val phone: Boolean = false,
) {
    enum class Access { FULL, PARTIAL, NONE }

    interface Listener {
        fun onPicked(uris: List<Uri>)
        fun onCamera(video: Boolean)
        fun onFiles()
        fun onClipboard()
        fun onAskAccess()
        fun onEdit(uri: Uri)
        fun onCancel()
        fun onPhone() {}
    }

    private class Media(val uri: Uri, val video: Boolean, val durationMs: Long)

    private val dialog = BottomSheetDialog(activity).apply {
        if (dark != null) delegate.localNightMode = if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
    }
    private val media = ArrayList<Media>()
    private val picked = ArrayList<Uri>()
    /** A photo's edited copy, by the original's address. */
    private val edits = HashMap<Uri, Uri>()
    private val ui = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(4)
    private val thumbs = object : LruCache<Uri, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: Uri, value: Bitmap) = value.byteCount
    }
    private var done = false
    private lateinit var attach: View
    private lateinit var attachCount: TextView
    private lateinit var sources: View
    private lateinit var count: TextView
    private lateinit var adapter: Grid

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, activity.resources.displayMetrics)
    private fun dp(v: Int) = dp(v.toFloat()).toInt()
    private fun color(id: Int) = ContextCompat.getColor(activity, id)

    fun show() {
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(View(activity).apply {
            background = GradientDrawable().apply { cornerRadius = dp(2f); setColor(color(R.color.muted)) }
        }, LinearLayout.LayoutParams(dp(32), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) })

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(8))
        }
        header.addView(TextView(activity).apply {
            setText(R.string.gallery)
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(color(R.color.text))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        count = TextView(activity).apply { textSize = 14f; setTextColor(color(R.color.accent)) }
        header.addView(count)
        root.addView(header)

        val grid = RecyclerView(activity).apply {
            layoutManager = GridLayoutManager(activity, 3)
            setPadding(dp(4), 0, dp(4), dp(4))
            clipToPadding = false
            itemAnimator = null
        }
        adapter = Grid()
        grid.adapter = adapter
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(actions(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(88)))

        dialog.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height))
        dialog.behavior.apply {
            peekHeight = height
            state = BottomSheetBehavior.STATE_EXPANDED
            skipCollapsed = true
        }
        dialog.setOnDismissListener {
            pool.shutdownNow()
            if (!done) listener.onCancel()
        }
        dialog.show()
        if (access != Access.NONE) load()
    }

    /** The editor's answer for [original]: its edited copy, picked; null for no change. */
    fun edited(original: Uri, result: Uri?) {
        if (result != null && result != original) {
            edits[original] = result
            thumbs.remove(result)
        }
        if (original !in picked) picked.add(original)
        changed()
    }

    private fun finish(action: () -> Unit) {
        done = true
        dialog.dismiss()
        action()
    }

    /** The row under the grid: round buttons for the other sources, or Attach once something is picked. */
    private fun actions(): View {
        val bar = FrameLayout(activity)
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun source(label: Int, icon: Int, tint: Int, onClick: () -> Unit) {
            val item = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                setOnClickListener { onClick() }
            }
            item.addView(ImageView(activity).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(Color.WHITE)
                scaleType = ImageView.ScaleType.CENTER
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(tint) }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            item.addView(TextView(activity).apply {
                setText(label)
                textSize = 12f
                setTextColor(color(R.color.muted_text))
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
            row.addView(item, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        source(R.string.camera, R.drawable.ic_camera, 0xFF3A8DFF.toInt()) { finish { listener.onCamera(false) } }
        source(R.string.video, R.drawable.ic_video, 0xFFF0524F.toInt()) { finish { listener.onCamera(true) } }
        if (clipboardHasMedia) source(R.string.clipboard, R.drawable.ic_paste, 0xFFF5A623.toInt()) { finish { listener.onClipboard() } }
        source(R.string.files, R.drawable.ic_file, 0xFF2BB673.toInt()) { finish { listener.onFiles() } }
        if (phone) source(R.string.agent_phone, R.drawable.ic_phone, 0xFF8E6CEF.toInt()) { finish { listener.onPhone() } }
        sources = row
        bar.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { setMargins(0, dp(8), 0, dp(8)) })

        // Attach: a pill with the number picked.
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(26f); setColor(color(R.color.accent)) }
            visibility = View.GONE
            setOnClickListener {
                val list = picked.map { edits[it] ?: it }
                finish { listener.onPicked(list) }
            }
        }
        pill.addView(TextView(activity).apply {
            setText(R.string.attach)
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        })
        attachCount = TextView(activity).apply {
            setTextColor(color(R.color.accent))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minWidth = dp(22)
            setPadding(dp(6), 0, dp(6), 0)
            background = GradientDrawable().apply { cornerRadius = dp(11f); setColor(Color.WHITE) }
        }
        pill.addView(attachCount, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(22)).apply { marginStart = dp(8) })
        attach = pill
        bar.addView(pill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52), Gravity.CENTER_VERTICAL).apply { setMargins(dp(16), 0, dp(16), 0) })
        return bar
    }

    /** The newest photos and videos, newest first. */
    private fun load() {
        pool.execute {
            val found = ArrayList<Media>()
            val files = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val cols = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE, MediaStore.MediaColumns.DURATION)
            val sel = "${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (?, ?)"
            val args = arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString(), MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO.toString())
            runCatching {
                activity.contentResolver.query(files, cols, sel, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                    while (c.moveToNext() && found.size < 600) {
                        val id = c.getLong(0)
                        val video = c.getInt(1) == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO
                        val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                        found.add(Media(ContentUris.withAppendedId(base, id), video, if (c.isNull(2)) 0 else c.getLong(2)))
                    }
                }
            }
            ui.post {
                media.clear()
                media.addAll(found)
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun toggle(uri: Uri) {
        val i = picked.indexOf(uri)
        if (i >= 0) picked.removeAt(i) else picked.add(uri)
        changed()
    }

    private fun changed() {
        val n = picked.size
        attachCount.text = n.toString()
        count.text = if (n > 0) activity.getString(R.string.picked_n, n) else ""
        attach.visibility = if (n == 0) View.GONE else View.VISIBLE
        // As in Telegram: while something is picked, the row is Attach alone.
        sources.visibility = if (n == 0) View.VISIBLE else View.INVISIBLE
        adapter.notifyDataSetChanged()
    }

    /** A square cell: the thumbnail, the pick's circle, a video's length, the edited mark. */
    private inner class Cell(context: Context) : FrameLayout(context) {
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val check = TextView(context).apply { gravity = Gravity.CENTER; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; textSize = 12f }
        val checkArea = FrameLayout(context)
        val length = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply { cornerRadius = dp(8f); setColor(0x88000000.toInt()) }
        }
        val editedMark = ImageView(context).apply {
            setImageResource(R.drawable.ic_edit)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x88000000.toInt()) }
        }
        val label = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        var uri: Uri? = null

        init {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, dp(6f))
            }
            setBackgroundColor(color(R.color.tile))
            addView(image, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            checkArea.addView(check, LayoutParams(dp(24), dp(24), Gravity.END or Gravity.TOP).apply { setMargins(0, dp(6), dp(6), 0) })
            addView(checkArea, LayoutParams(dp(52), dp(52), Gravity.END or Gravity.TOP))
            addView(length, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.START or Gravity.BOTTOM).apply { setMargins(dp(6), 0, 0, dp(6)) })
            addView(editedMark, LayoutParams(dp(22), dp(22), Gravity.END or Gravity.BOTTOM).apply { setMargins(0, 0, dp(6), dp(6)) })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) = super.onMeasure(widthMeasureSpec, widthMeasureSpec)

        fun tile(icon: Int, text: Int, onClick: () -> Unit, onLong: (() -> Unit)? = null) {
            uri = null
            image.setImageDrawable(null)
            image.scaleX = 1f; image.scaleY = 1f
            checkArea.visibility = View.GONE
            length.visibility = View.GONE
            editedMark.visibility = View.GONE
            label.visibility = View.VISIBLE
            label.removeAllViews()
            label.addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = ColorStateList.valueOf(color(R.color.text))
            }, LinearLayout.LayoutParams(dp(32), dp(32)))
            label.addView(TextView(context).apply {
                setText(text)
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(color(R.color.text))
                setPadding(dp(6), dp(4), dp(6), 0)
            })
            setOnClickListener { onClick() }
            setOnLongClickListener(onLong?.let { l -> View.OnLongClickListener { l(); true } })
        }
    }

    private inner class Grid : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        /** The camera tile, then (with no or partial access) a tile asking for more. */
        private val lead get() = if (access == Access.FULL) 1 else 2

        override fun getItemCount() = media.size + lead

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val cell = Cell(activity)
            val m = dp(2)
            cell.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(m, m, m, m) }
            return object : RecyclerView.ViewHolder(cell) {}
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val cell = holder.itemView as Cell
            if (position == 0) {
                cell.tile(R.drawable.ic_camera, R.string.camera, { finish { listener.onCamera(false) } }, { finish { listener.onCamera(true) } })
                return
            }
            if (position < lead) {
                cell.tile(R.drawable.ic_lock_open, if (access == Access.NONE) R.string.allow_photos else R.string.more_photos, { finish { listener.onAskAccess() } })
                return
            }
            val item = media[position - lead]
            cell.uri = item.uri
            cell.label.visibility = View.GONE
            cell.checkArea.visibility = View.VISIBLE
            cell.length.visibility = if (item.video) View.VISIBLE else View.GONE
            if (item.video) {
                val s = item.durationMs / 1000
                cell.length.text = "%d:%02d".format(s / 60, s % 60)
            }
            val edited = edits[item.uri]
            cell.editedMark.visibility = if (edited != null) View.VISIBLE else View.GONE
            val n = picked.indexOf(item.uri)
            cell.check.text = if (n >= 0) (n + 1).toString() else ""
            cell.check.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (n >= 0) color(R.color.accent) else 0x40000000)
                setStroke(dp(2), Color.WHITE)
            }
            val target = if (n >= 0) 0.86f else 1f
            if (cell.image.scaleX != target) cell.image.animate().scaleX(target).scaleY(target).setDuration(140).start()
            cell.checkArea.setOnClickListener { toggle(item.uri) }
            // A photo opens in the editor; a video has nothing to edit and is picked.
            cell.setOnClickListener { if (item.video) toggle(item.uri) else listener.onEdit(item.uri) }
            cell.setOnLongClickListener(null)

            val shown = edited ?: item.uri
            val cached = thumbs.get(shown)
            cell.image.setImageBitmap(cached)
            if (cached == null && !pool.isShutdown) pool.execute {
                val bmp = runCatching { activity.contentResolver.loadThumbnail(shown, Size(360, 360), null) }.getOrNull()
                    ?: return@execute
                thumbs.put(shown, bmp)
                ui.post { if (cell.uri == item.uri) cell.image.setImageBitmap(bmp) }
            }
        }
    }
}
