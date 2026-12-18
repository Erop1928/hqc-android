package one.hqc.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The photo editor's canvas. The picture keeps its pixels; a rotation (a quarter turn at a time),
 * a crop (in the rotated picture) and the marks drawn over it (a stroke, an arrow, an oval, a
 * text) are kept apart, the marks in the picture's own coordinates, so a rotation or a crop made
 * after them moves them with the picture. [export] renders the result at the picture's resolution.
 */
class EditorView(context: Context) : View(context) {
    enum class Tool { NONE, BRUSH, ARROW, OVAL, TEXT }

    abstract class Mark(var color: Int, val width: Float) {
        abstract fun draw(c: Canvas, p: Paint)
    }

    class Stroke(color: Int, width: Float) : Mark(color, width) {
        val path = Path()
        var last = PointF()
        override fun draw(c: Canvas, p: Paint) {
            p.style = Paint.Style.STROKE
            p.strokeWidth = width
            p.color = color
            c.drawPath(path, p)
        }
    }

    class Arrow(color: Int, width: Float, val a: PointF, val b: PointF) : Mark(color, width) {
        override fun draw(c: Canvas, p: Paint) {
            p.color = color
            p.strokeWidth = width
            p.style = Paint.Style.STROKE
            val angle = atan2(b.y - a.y, b.x - a.x)
            val head = max(width * 3.5f, 1f)
            // The shaft stops inside the head, so its round end does not show past the point.
            val sx = b.x - cos(angle) * head * 0.6f
            val sy = b.y - sin(angle) * head * 0.6f
            c.drawLine(a.x, a.y, sx, sy, p)
            val spread = Math.toRadians(26.0).toFloat()
            val tri = Path().apply {
                moveTo(b.x, b.y)
                lineTo(b.x - cos(angle - spread) * head * 1.3f, b.y - sin(angle - spread) * head * 1.3f)
                lineTo(b.x - cos(angle + spread) * head * 1.3f, b.y - sin(angle + spread) * head * 1.3f)
                close()
            }
            p.style = Paint.Style.FILL_AND_STROKE
            p.strokeWidth = width * 0.5f
            c.drawPath(tri, p)
        }
    }

    class Oval(color: Int, width: Float, val a: PointF, val b: PointF) : Mark(color, width) {
        override fun draw(c: Canvas, p: Paint) {
            p.color = color
            p.strokeWidth = width
            p.style = Paint.Style.STROKE
            c.drawOval(min(a.x, b.x), min(a.y, b.y), max(a.x, b.x), max(a.y, b.y), p)
        }
    }

    /** A text, centred on (x, y), turned by `angle` degrees so it reads upright on screen. */
    class Label(color: Int, val size: Float, var text: String, var x: Float, var y: Float, val angle: Float) : Mark(color, size) {
        override fun draw(c: Canvas, p: Paint) {
            c.save()
            c.translate(x, y)
            c.rotate(angle)
            p.textSize = size
            p.typeface = Typeface.DEFAULT_BOLD
            p.textAlign = Paint.Align.CENTER
            val lines = text.split('\n')
            val lh = size * 1.15f
            var ty = -lh * (lines.size - 1) / 2f + size * 0.35f
            for (line in lines) {
                // A dark outline keeps the text readable on any picture.
                p.style = Paint.Style.STROKE
                p.strokeWidth = size / 7f
                p.color = if (Color.luminance(color) < 0.05f) 0xCCFFFFFF.toInt() else 0xB3000000.toInt()
                c.drawText(line, 0f, ty, p)
                p.style = Paint.Style.FILL
                p.color = color
                c.drawText(line, 0f, ty, p)
                ty += lh
            }
            c.restore()
            p.textAlign = Paint.Align.LEFT
        }

        /** True when (px, py), in the picture's coordinates, falls on the text. */
        fun hit(px: Float, py: Float, p: Paint): Boolean {
            p.textSize = size
            p.typeface = Typeface.DEFAULT_BOLD
            val lines = text.split('\n')
            val w = lines.maxOf { p.measureText(it) } / 2f + size * 0.4f
            val h = size * 1.15f * lines.size / 2f + size * 0.4f
            val r = Math.toRadians(-angle.toDouble())
            val dx = px - x
            val dy = py - y
            val lx = (dx * cos(r) - dy * sin(r)).toFloat()
            val ly = (dx * sin(r) + dy * cos(r)).toFloat()
            return abs(lx) <= w && abs(ly) <= h
        }
    }

    var bitmap: Bitmap? = null
        set(v) {
            field = v
            if (v != null) crop = RectF(0f, 0f, v.width.toFloat(), v.height.toFloat())
            invalidate()
        }

    /** Quarter turns clockwise: 0, 90, 180 or 270. */
    var rotation90 = 0
        private set
    /** The crop, in the rotated picture. */
    private var crop = RectF()
    private val marks = ArrayList<Mark>()
    private val undos = ArrayList<() -> Unit>()

    var tool = Tool.NONE
    var color = Color.parseColor("#FF3B30")
    /** The width of a new mark, in dp on screen. */
    var widthDp = 6f
    var cropping = false
        private set
    private var draft = RectF()

    /** Called when what can be undone changes. */
    var onChange: (() -> Unit)? = null
    /** A tap with the text tool: where, in the picture, and the text it hit (null for a new one). */
    var onText: ((Float, Float, Label?) -> Unit)? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dim = Paint().apply { color = 0xB0000000.toInt() }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE }
    private val density = resources.displayMetrics.density

    val canUndo get() = undos.isNotEmpty()
    val edited get() = undos.isNotEmpty()

    // --- Geometry ------------------------------------------------------------------------------

    private fun rotatedSize(): PointF {
        val b = bitmap ?: return PointF(1f, 1f)
        return if (rotation90 % 180 == 0) PointF(b.width.toFloat(), b.height.toFloat()) else PointF(b.height.toFloat(), b.width.toFloat())
    }

    /** The picture → the rotated picture. */
    private fun rotationMatrix(): Matrix {
        val b = bitmap ?: return Matrix()
        val w = b.width.toFloat()
        val h = b.height.toFloat()
        return Matrix().apply {
            postRotate(rotation90.toFloat())
            when (rotation90) {
                90 -> postTranslate(h, 0f)
                180 -> postTranslate(w, h)
                270 -> postTranslate(0f, w)
            }
        }
    }

    /** What is on screen, in the rotated picture: all of it while cropping, else the crop. */
    private fun shown(): RectF = if (cropping) RectF(0f, 0f, rotatedSize().x, rotatedSize().y) else crop

    /** The rotated picture → the screen. */
    private fun fitMatrix(): Matrix {
        val s = shown()
        val pad = if (cropping) 24 * density else 0f
        val aw = width - paddingLeft - paddingRight - 2 * pad
        val ah = height - paddingTop - paddingBottom - 2 * pad
        val scale = min(aw / s.width(), ah / s.height())
        val dx = paddingLeft + pad + (aw - s.width() * scale) / 2f
        val dy = paddingTop + pad + (ah - s.height() * scale) / 2f
        return Matrix().apply {
            postTranslate(-s.left, -s.top)
            postScale(scale, scale)
            postTranslate(dx, dy)
        }
    }

    private fun scale(): Float = FloatArray(9).also { fitMatrix().getValues(it) }[Matrix.MSCALE_X]

    /** The screen → the picture. */
    private fun toImage(x: Float, y: Float): PointF {
        val m = rotationMatrix().apply { postConcat(fitMatrix()) }
        val inv = Matrix()
        m.invert(inv)
        val pt = floatArrayOf(x, y)
        inv.mapPoints(pt)
        return PointF(pt[0], pt[1])
    }

    // --- Drawing ---------------------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        val fit = fitMatrix()
        canvas.save()
        canvas.concat(fit)
        canvas.clipRect(shown())
        canvas.concat(rotationMatrix())
        canvas.drawBitmap(b, 0f, 0f, paint)
        for (m in marks) m.draw(canvas, paint)
        canvas.restore()
        if (cropping) drawCrop(canvas, fit)
    }

    private fun drawCrop(canvas: Canvas, fit: Matrix) {
        val r = RectF(draft)
        fit.mapRect(r)
        val full = RectF(shown())
        fit.mapRect(full)
        canvas.drawRect(full.left, full.top, full.right, r.top, dim)
        canvas.drawRect(full.left, r.bottom, full.right, full.bottom, dim)
        canvas.drawRect(full.left, r.top, r.left, r.bottom, dim)
        canvas.drawRect(r.right, r.top, full.right, r.bottom, dim)
        frame.strokeWidth = 1 * density
        frame.alpha = 120
        for (i in 1..2) {
            val x = r.left + r.width() * i / 3f
            val y = r.top + r.height() * i / 3f
            canvas.drawLine(x, r.top, x, r.bottom, frame)
            canvas.drawLine(r.left, y, r.right, y, frame)
        }
        frame.alpha = 255
        frame.strokeWidth = 1.5f * density
        canvas.drawRect(r, frame)
        // Corner brackets.
        frame.strokeWidth = 4 * density
        val l = 20 * density
        val o = 2 * density
        for ((cx, cy, sx, sy) in listOf(
            floatArrayOf(r.left - o, r.top - o, 1f, 1f), floatArrayOf(r.right + o, r.top - o, -1f, 1f),
            floatArrayOf(r.left - o, r.bottom + o, 1f, -1f), floatArrayOf(r.right + o, r.bottom + o, -1f, -1f),
        )) {
            canvas.drawLine(cx, cy, cx + sx * l, cy, frame)
            canvas.drawLine(cx, cy, cx, cy + sy * l, frame)
        }
    }

    private operator fun FloatArray.component4() = this[3]

    // --- Editing ----------------------------------------------------------------------------

    private fun push(undo: () -> Unit) {
        undos.add(undo)
        onChange?.invoke()
    }

    fun undo() {
        undos.removeLastOrNull()?.invoke()
        onChange?.invoke()
        invalidate()
    }

    /** A quarter turn counter-clockwise; the crop turns with the picture. */
    fun rotateLeft() {
        bitmap ?: return
        val prevRot = rotation90
        val prevCrop = RectF(crop)
        val prevDraft = RectF(draft)
        val w = rotatedSize().x
        fun turn(c: RectF) = RectF(c.top, w - c.right, c.bottom, w - c.left)
        crop = turn(crop)
        if (cropping) draft = turn(draft)
        rotation90 = (rotation90 + 270) % 360
        push {
            rotation90 = prevRot
            crop = prevCrop
            if (cropping) draft = prevDraft
        }
        invalidate()
    }

    fun startCrop() {
        cropping = true
        draft = RectF(crop)
        invalidate()
    }

    fun resetCrop() {
        draft = RectF(0f, 0f, rotatedSize().x, rotatedSize().y)
        invalidate()
    }

    fun endCrop(apply: Boolean) {
        if (apply && draft != crop) {
            val prev = RectF(crop)
            crop = RectF(draft)
            push { crop = prev }
        }
        cropping = false
        invalidate()
    }

    fun addText(x: Float, y: Float, text: String) {
        val label = Label(color, 30 * density / scale(), text, x, y, -rotation90.toFloat())
        marks.add(label)
        push { marks.remove(label) }
        invalidate()
    }

    fun editText(label: Label, text: String) {
        val prev = label.text
        val prevColor = label.color
        if (text.isBlank()) {
            val i = marks.indexOf(label)
            marks.remove(label)
            push { marks.add(i.coerceAtMost(marks.size), label) }
        } else {
            label.text = text
            label.color = color
            push { label.text = prev; label.color = prevColor }
        }
        invalidate()
    }

    // --- Touch -------------------------------------------------------------------------------

    private var live: Mark? = null
    private var dragLabel: Label? = null
    private var dragFrom = PointF()
    private var dragStart = PointF()
    private var labelOrigin = PointF()
    private var moved = false
    /** While cropping: which edges a drag moves (l, t, r, b), all four to move the frame. */
    private var cropEdges = BooleanArray(4)
    private var cropLast = PointF()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        bitmap ?: return false
        if (cropping) return cropTouch(e)
        val p = toImage(e.x, e.y)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                moved = false
                dragStart = PointF(e.x, e.y)
                dragLabel = if (tool == Tool.TEXT || tool == Tool.NONE) marks.filterIsInstance<Label>().lastOrNull { it.hit(p.x, p.y, paint) } else null
                dragLabel?.let {
                    dragFrom = PointF(it.x - p.x, it.y - p.y)
                    labelOrigin = PointF(it.x, it.y)
                    return true
                }
                val w = widthDp * density / scale()
                live = when (tool) {
                    Tool.BRUSH -> Stroke(color, w).apply { path.moveTo(p.x, p.y); path.lineTo(p.x + 0.01f, p.y); last = p }
                    Tool.ARROW -> Arrow(color, w, PointF(p.x, p.y), PointF(p.x, p.y))
                    Tool.OVAL -> Oval(color, w, PointF(p.x, p.y), PointF(p.x, p.y))
                    else -> null
                }
                live?.let { marks.add(it) }
                return tool != Tool.NONE
            }
            MotionEvent.ACTION_MOVE -> {
                if (hypot(e.x - dragStart.x, e.y - dragStart.y) > 8 * density) moved = true
                dragLabel?.let { it.x = p.x + dragFrom.x; it.y = p.y + dragFrom.y; invalidate(); return true }
                when (val m = live) {
                    is Stroke -> {
                        m.path.quadTo(m.last.x, m.last.y, (m.last.x + p.x) / 2, (m.last.y + p.y) / 2)
                        m.last = p
                    }
                    is Arrow -> m.b.set(p.x, p.y)
                    is Oval -> m.b.set(p.x, p.y)
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val label = dragLabel
                dragLabel = null
                if (label != null) {
                    if (moved) {
                        val o = PointF(labelOrigin.x, labelOrigin.y)
                        push { label.x = o.x; label.y = o.y }
                    } else if (e.actionMasked == MotionEvent.ACTION_UP && tool == Tool.TEXT) onText?.invoke(label.x, label.y, label)
                    invalidate()
                    return true
                }
                val m = live
                live = null
                if (m != null) {
                    val keep = when (m) {
                        is Arrow -> hypot(m.b.x - m.a.x, m.b.y - m.a.y) * scale() > 12 * density
                        is Oval -> hypot(m.b.x - m.a.x, m.b.y - m.a.y) * scale() > 12 * density
                        else -> e.actionMasked == MotionEvent.ACTION_UP
                    }
                    if (keep) push { marks.remove(m) } else marks.remove(m)
                } else if (tool == Tool.TEXT && e.actionMasked == MotionEvent.ACTION_UP && !moved) {
                    onText?.invoke(p.x, p.y, null)
                }
                invalidate()
            }
        }
        return true
    }

    private fun cropTouch(e: MotionEvent): Boolean {
        val fit = fitMatrix()
        val s = scale()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val r = RectF(draft)
                fit.mapRect(r)
                val t = 28 * density
                val l = abs(e.x - r.left) < t
                val rt = abs(e.x - r.right) < t
                val tp = abs(e.y - r.top) < t
                val bt = abs(e.y - r.bottom) < t
                val inY = e.y > r.top - t && e.y < r.bottom + t
                val inX = e.x > r.left - t && e.x < r.right + t
                cropEdges = booleanArrayOf(l && inY, tp && inX, rt && inY && !l, bt && inX && !tp)
                if (cropEdges.none { it }) cropEdges = if (r.contains(e.x, e.y)) BooleanArray(4) { true } else BooleanArray(4)
                cropLast = PointF(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (e.x - cropLast.x) / s
                val dy = (e.y - cropLast.y) / s
                cropLast = PointF(e.x, e.y)
                val size = rotatedSize()
                val minSide = 56 * density / s
                if (cropEdges.all { it }) {
                    val mx = dx.coerceIn(-draft.left, size.x - draft.right)
                    val my = dy.coerceIn(-draft.top, size.y - draft.bottom)
                    draft.offset(mx, my)
                } else {
                    if (cropEdges[0]) draft.left = (draft.left + dx).coerceIn(0f, draft.right - minSide)
                    if (cropEdges[1]) draft.top = (draft.top + dy).coerceIn(0f, draft.bottom - minSide)
                    if (cropEdges[2]) draft.right = (draft.right + dx).coerceIn(draft.left + minSide, size.x)
                    if (cropEdges[3]) draft.bottom = (draft.bottom + dy).coerceIn(draft.top + minSide, size.y)
                }
                invalidate()
            }
        }
        return true
    }

    // --- Output ------------------------------------------------------------------------------

    /** The edited picture at the picture's own resolution. */
    fun export(): Bitmap {
        val b = bitmap!!
        val out = Bitmap.createBitmap(max(1, crop.width().toInt()), max(1, crop.height().toInt()), Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.translate(-crop.left, -crop.top)
        c.concat(rotationMatrix())
        c.drawBitmap(b, 0f, 0f, paint)
        for (m in marks) m.draw(c, paint)
        return out
    }
}
