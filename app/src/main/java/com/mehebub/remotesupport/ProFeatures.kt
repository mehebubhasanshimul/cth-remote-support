package com.mehebub.remotesupport

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View

/**
 * v3.2.0 pro helpers (framework only, no AndroidX):
 * - AnnotationView: local drawing overlay on the controller screen.
 *   Strokes stay on this phone; they are never sent to the host.
 * - BarGraphView: tiny latency/FPS bar graph for the pro dashboard.
 */
class AnnotationView(context: Context) : View(context) {

    /** When false, touches pass through to the screen view below. */
    var drawingEnabled: Boolean = false
        set(value) {
            field = value
            isClickable = value
            isFocusable = value
        }

    private val strokes = mutableListOf<Path>()
    private var current: Path? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFC400")
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        isClickable = false
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun clearStrokes() {
        strokes.clear()
        current = null
        invalidate()
    }

    fun hasStrokes(): Boolean = strokes.isNotEmpty() || current != null

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!drawingEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                current = Path().apply { moveTo(event.x, event.y) }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                current?.lineTo(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                current?.let { strokes.add(it) }
                current = null
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        for (path in strokes) canvas.drawPath(path, paint)
        current?.let { canvas.drawPath(it, paint) }
    }

    /**
     * Composite the strokes onto a copy of [source] (the last screen frame),
     * scaling view coordinates into bitmap coordinates.
     */
    fun compositeOnto(source: Bitmap): Bitmap {
        val out = source.copy(Bitmap.Config.ARGB_8888, true)
        if (width == 0 || height == 0) return out
        val canvas = Canvas(out)
        canvas.scale(out.width.toFloat() / width, out.height.toFloat() / height)
        val scaledPaint = Paint(paint).apply {
            strokeWidth = paint.strokeWidth * width / out.width.toFloat().coerceAtLeast(1f)
        }
        for (path in strokes) canvas.drawPath(path, scaledPaint)
        current?.let { canvas.drawPath(it, scaledPaint) }
        return out
    }
}

/** Latency bar graph with honest scaling: log scale against at least
 *  1000 ms (so similar values are not all full-height), colored by
 *  health — green <=150 ms, amber <=400 ms, red above. */
class BarGraphView(context: Context) : View(context) {

    var values: List<Float> = emptyList()
        set(value) {
            field = value
            invalidate()
        }
    var barColor: Int = Color.parseColor("#00E5A0")

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2A2D5C")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34376B")
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return
        val scale = maxOf(1000f, values.maxOrNull() ?: 0f)
        fun yFor(value: Float): Float {
            val ratio = (kotlin.math.ln(1f + value.coerceAtLeast(0f)) /
                kotlin.math.ln(1f + scale)).coerceIn(0f, 1f)
            return h - 2f - ratio * (h - 8f)
        }
        // Gridlines at 150 / 400 / 1000 ms.
        for (mark in listOf(150f, 400f, 1000f)) {
            if (mark <= scale) canvas.drawRect(0f, yFor(mark), w, yFor(mark) + 1f, gridPaint)
        }
        canvas.drawRect(0f, h - 2f, w, h, basePaint)
        if (values.isEmpty()) return
        val slot = w / values.size.coerceAtLeast(1)
        val barWidth = (slot * 0.62f).coerceAtLeast(2f)
        values.forEachIndexed { index, value ->
            paint.color = when {
                value <= 150f -> barColor
                value <= 400f -> Color.parseColor("#FFC400")
                else -> Color.parseColor("#FF5252")
            }
            val top = minOf(yFor(value), h - 4f)
            val left = index * slot + (slot - barWidth) / 2f
            canvas.drawRect(left, top, left + barWidth, h - 2f, paint)
        }
    }
}
