package one.hqc.app

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File
import kotlin.math.max

/**
 * The photo editor: crop, a quarter turn, a text, a free stroke, an arrow and an oval, in the
 * colour and width picked below; Undo takes back the last step. Done hands back the edited
 * picture as a new file (the original stays as it is), or the original when nothing was changed.
 */
class EditorActivity : AppCompatActivity() {
    private lateinit var editor: EditorView
    private lateinit var undo: ImageButton
    private lateinit var done: ImageButton
    private lateinit var tools: LinearLayout
    private lateinit var options: LinearLayout
    private lateinit var cropRow: LinearLayout
    private val toolButtons = HashMap<EditorView.Tool, ImageButton>()
    private val colorDots = ArrayList<Pair<Int, View>>()
    private val widthDots = ArrayList<Pair<Float, View>>()
    private lateinit var source: Uri

    private val accent by lazy { ContextCompat.getColor(this, R.color.accent) }
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private fun dp(v: Int) = dp(v.toFloat()).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        source = intent.data ?: return finish()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        root.addView(topBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
        val stage = FrameLayout(this)
        editor = EditorView(this)
        stage.addView(editor, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val spinner = ProgressBar(this)
        stage.addView(spinner, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
        root.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(bottomPanel(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }

        editor.onChange = { refresh() }
        editor.onText = { x, y, label -> askText(x, y, label) }
        pickTool(EditorView.Tool.BRUSH)
        refresh()

        Thread {
            val bmp = runCatching { load(source) }.getOrNull()
            runOnUiThread {
                spinner.visibility = View.GONE
                if (bmp == null) {
                    Toast.makeText(this, getString(R.string.open_failed, source.lastPathSegment ?: ""), Toast.LENGTH_SHORT).show()
                    setResult(RESULT_CANCELED)
                    finish()
                } else editor.bitmap = bmp
            }
        }.start()
    }

    /** The picture, upright as its EXIF says, at most 4096 px on its long side. */
    private fun load(uri: Uri): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        val long = max(w, h)
        if (long > MAX_SIDE) decoder.setTargetSize(w * MAX_SIDE / long, h * MAX_SIDE / long)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

    // --- Bars ----------------------------------------------------------------------------------

    private fun iconButton(icon: Int, description: Int, onClick: () -> Unit) = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(Color.WHITE)
        background = null
        contentDescription = getString(description)
        scaleType = android.widget.ImageView.ScaleType.CENTER
        setOnClickListener { onClick() }
    }

    private fun topBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(8), 0)
        }
        bar.addView(iconButton(R.drawable.ic_close, R.string.cancel) { setResult(RESULT_CANCELED); finish() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        undo = iconButton(R.drawable.ic_undo, R.string.undo) { editor.undo() }
        bar.addView(undo, LinearLayout.LayoutParams(dp(48), dp(48)))
        done = iconButton(R.drawable.ic_check, R.string.done) { finishEditing() }.apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) }
        }
        bar.addView(done, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(8) })
        return bar
    }

    private fun bottomPanel(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(8))
        }

        // Colours and widths, for the drawing tools and text.
        options = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        for (c in COLORS) {
            val dot = View(this)
            dot.setOnClickListener { editor.color = c; refresh() }
            options.addView(dot, LinearLayout.LayoutParams(dp(30), dp(30)).apply { setMargins(dp(5), dp(6), dp(5), dp(6)) })
            colorDots.add(c to dot)
        }
        options.addView(View(this).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(dp(1), dp(24)).apply { setMargins(dp(8), 0, dp(8), 0) })
        for (w in WIDTHS) {
            val holder = FrameLayout(this)
            val dot = View(this)
            holder.addView(dot, FrameLayout.LayoutParams(dp(6 + w * 1.6f).toInt().coerceAtMost(dp(22)), dp(6 + w * 1.6f).toInt().coerceAtMost(dp(22)), Gravity.CENTER))
            holder.setOnClickListener { editor.widthDp = w; refresh() }
            options.addView(holder, LinearLayout.LayoutParams(dp(34), dp(34)))
            widthDots.add(w to dot)
        }
        panel.addView(options, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // While cropping: turn, reset, cancel, apply.
        cropRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        cropRow.addView(iconButton(R.drawable.ic_close, R.string.cancel) { editor.endCrop(false); refresh() }, LinearLayout.LayoutParams(dp(52), dp(52)))
        cropRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        cropRow.addView(iconButton(R.drawable.ic_rotate, R.string.rotate) { editor.rotateLeft() }, LinearLayout.LayoutParams(dp(52), dp(52)))
        cropRow.addView(TextView(this).apply {
            setText(R.string.reset)
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
            setOnClickListener { editor.resetCrop() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)))
        cropRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        cropRow.addView(iconButton(R.drawable.ic_check, R.string.done) { editor.endCrop(true); refresh() }.apply {
            imageTintList = ColorStateList.valueOf(accent)
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        panel.addView(cropRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun tool(icon: Int, label: Int, onClick: () -> Unit): ImageButton {
            val b = iconButton(icon, label, onClick)
            tools.addView(b, LinearLayout.LayoutParams(0, dp(52), 1f))
            return b
        }
        tool(R.drawable.ic_crop, R.string.crop) { editor.startCrop(); refresh() }
        tool(R.drawable.ic_rotate, R.string.rotate) { editor.rotateLeft() }
        toolButtons[EditorView.Tool.BRUSH] = tool(R.drawable.ic_brush, R.string.brush) { pickTool(EditorView.Tool.BRUSH) }
        toolButtons[EditorView.Tool.ARROW] = tool(R.drawable.ic_arrow, R.string.arrow) { pickTool(EditorView.Tool.ARROW) }
        toolButtons[EditorView.Tool.OVAL] = tool(R.drawable.ic_circle, R.string.oval) { pickTool(EditorView.Tool.OVAL) }
        toolButtons[EditorView.Tool.TEXT] = tool(R.drawable.ic_text, R.string.text) { pickTool(EditorView.Tool.TEXT) }
        panel.addView(tools, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return panel
    }

    private fun pickTool(t: EditorView.Tool) {
        editor.tool = if (editor.tool == t) EditorView.Tool.NONE else t
        refresh()
    }

    /** The bars after a change: the picked tool, colour and width, Undo, the crop row. */
    private fun refresh() {
        val cropping = editor.cropping
        tools.visibility = if (cropping) View.GONE else View.VISIBLE
        cropRow.visibility = if (cropping) View.VISIBLE else View.GONE
        options.visibility = if (!cropping && editor.tool != EditorView.Tool.NONE) View.VISIBLE else View.INVISIBLE
        undo.isEnabled = editor.canUndo
        undo.alpha = if (editor.canUndo) 1f else 0.35f
        for ((t, b) in toolButtons) {
            val on = editor.tool == t
            b.imageTintList = ColorStateList.valueOf(if (on) accent else Color.WHITE)
            b.background = if (on) GradientDrawable().apply { cornerRadius = dp(14f); setColor(0x22FFFFFF) } else null
        }
        for ((c, dot) in colorDots) {
            val on = editor.color == c
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                setStroke(if (on) dp(3) else dp(1), if (on) Color.WHITE else 0x55FFFFFF)
            }
            dot.scaleX = if (on) 1.15f else 1f
            dot.scaleY = dot.scaleX
        }
        for ((w, dot) in widthDots) {
            dot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (editor.widthDp == w) Color.WHITE else 0x77FFFFFF)
            }
        }
        // The text tool's size is fixed: widths are for strokes.
        val strokes = editor.tool != EditorView.Tool.TEXT
        for ((_, dot) in widthDots) (dot.parent as View).visibility = if (strokes) View.VISIBLE else View.GONE
    }

    private fun askText(x: Float, y: Float, label: EditorView.Label?) {
        val field = EditText(this).apply {
            setText(label?.text ?: "")
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field) }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.text)
            .setView(box)
            .setPositiveButton(R.string.done) { _, _ ->
                val t = field.text.toString().trimEnd()
                if (label != null) editor.editText(label, t) else if (t.isNotBlank()) editor.addText(x, y, t)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        field.requestFocus()
    }

    // --- Result --------------------------------------------------------------------------------

    private fun finishEditing() {
        if (editor.cropping) editor.endCrop(true)
        if (!editor.edited || editor.bitmap == null) {
            setResult(RESULT_OK, Intent().setData(source))
            finish()
            return
        }
        done.isEnabled = false
        Thread {
            val png = contentResolver.getType(source) == "image/png"
            val dir = File(cacheDir, "edited").apply { mkdirs() }
            val file = File(dir, "IMG_edit_${System.currentTimeMillis()}" + if (png) ".png" else ".jpg")
            val ok = runCatching {
                val out = editor.export()
                file.outputStream().use { out.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 92, it) }
            }.isSuccess
            runOnUiThread {
                if (ok) {
                    val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
                    setResult(RESULT_OK, Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } else setResult(RESULT_CANCELED)
                finish()
            }
        }.start()
    }

    companion object {
        const val MAX_SIDE = 4096
        val COLORS = intArrayOf(
            Color.parseColor("#FF3B30"), Color.parseColor("#FF9500"), Color.parseColor("#FFCC00"),
            Color.parseColor("#34C759"), Color.parseColor("#2AABEE"), Color.WHITE, Color.BLACK,
        )
        val WIDTHS = floatArrayOf(3f, 6f, 10f)
    }
}
