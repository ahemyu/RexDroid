package dev.rexdroid

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

class TerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onGridSize: ((Int, Int) -> Unit)? = null
    var onInput: ((String) -> Unit)? = null

    private val emu = VtScreen()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 11.5f * resources.displayMetrics.scaledDensity
    }
    private val bgPaint = Paint()
    private val textSize = paint.textSize
    private val cellW = paint.measureText("M").coerceAtLeast(1f)
    private val cellH: Float
    private val baseline: Float
    private val bgColor = 0xFF0F1419.toInt()
    private val fgColor = 0xFFD6DEEB.toInt()
    private val normalTypeface = Typeface.MONOSPACE
    private val boldTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val italicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
    private val boldItalicTypeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)

    var cols = 80
        private set
    var rows = 24
        private set

    private var scrollOffset = 0
    private var scrollAccum = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    init {
        val fm = paint.fontMetrics
        cellH = (fm.descent - fm.ascent).coerceAtLeast(1f)
        baseline = -fm.ascent
        bgPaint.color = bgColor
    }

    private fun computeGrid(w: Int = width, h: Int = height): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 80 to 24
        return maxOf(10, (w / cellW).toInt()) to maxOf(4, (h / cellH).toInt())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val (c, r) = computeGrid(w, h)
        if (c != cols || r != rows) {
            cols = c; rows = r
            onGridSize?.invoke(cols, rows)
        }
    }

    fun refreshGridSize() {
        val (c, r) = computeGrid()
        cols = c; rows = r
        onGridSize?.invoke(cols, rows)
    }

    fun clearGrid(c: Int = 80, r: Int = 24) {
        emu.resize(c, r)
        emu.reset()
        scrollOffset = 0
        invalidate()
    }

    fun showSnapshot(content: String, c: Int, r: Int) {
        emu.resize(c, r)
        emu.reset()
        emu.feed(content)
        scrollOffset = scrollOffset.coerceIn(0, emu.history.size)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(bgColor)
        val visible = minOf(emu.rows + 1, (height / cellH).toInt() + 1)
        val k = scrollOffset.coerceAtMost(emu.history.size)
        for (v in 0 until visible) {
            val line: Array<Cell> = (if (v < k) {
                emu.history.getOrNull(emu.history.size - k + v)
            } else {
                emu.grid.getOrNull(v - k)
            }) ?: continue
            drawLine(canvas, line, v * cellH)
        }
        if (scrollOffset == 0 && emu.cursorVisible && emu.cursorRow in 0 until emu.rows) {
            drawCursor(canvas)
        }
    }

    private fun drawLine(canvas: Canvas, line: Array<Cell>, yTop: Float) {
        val count = minOf(emu.cols, line.size)
        // Backgrounds first.
        for (col in 0 until count) {
            val cell = line[col]
            val bg = effectiveBg(cell)
            if (bg != bgColor) {
                bgPaint.color = bg
                canvas.drawRect(col * cellW, yTop, (col + 1) * cellW, yTop + cellH, bgPaint)
            }
        }
        // Then text in style runs.
        val sb = StringBuilder()
        var runStart = -1
        var runFg = fgColor
        var runAttr = 0

        fun flush(endCol: Int) {
            if (runStart < 0) return
            setTextPaint(runFg, runAttr)
            canvas.drawText(sb.toString(), runStart * cellW, yTop + baseline, paint)
            runStart = -1
            sb.setLength(0)
        }

        for (col in 0 until count) {
            val cell = line[col]
            if ((cell.attr and VtScreen.A_CONT) != 0) { flush(col); continue }
            val fg = effectiveFg(cell)
            val attr = cell.attr and (VtScreen.A_BOLD or VtScreen.A_ITALIC or VtScreen.A_UNDERLINE or
                VtScreen.A_DIM or VtScreen.A_STRIKE or VtScreen.A_INVERSE)
            if (runStart < 0) {
                runStart = col; runFg = fg; runAttr = attr
            } else if (fg != runFg || attr != runAttr) {
                flush(col)
                runStart = col; runFg = fg; runAttr = attr
            }
            sb.append(cell.text)
        }
        flush(count)
    }

    private fun effectiveFg(cell: Cell): Int {
        var fg = if (cell.fg == -1) fgColor else (0xFF000000.toInt() or cell.fg)
        if ((cell.attr and VtScreen.A_INVERSE) != 0) {
            fg = if (cell.bg == -1) bgColor else (0xFF000000.toInt() or cell.bg)
        }
        if ((cell.attr and VtScreen.A_DIM) != 0) fg = blend(fg, bgColor, 0.55f)
        return fg
    }

    private fun effectiveBg(cell: Cell): Int {
        var bg = if (cell.bg == -1) bgColor else (0xFF000000.toInt() or cell.bg)
        if ((cell.attr and VtScreen.A_INVERSE) != 0) {
            bg = if (cell.fg == -1) fgColor else (0xFF000000.toInt() or cell.fg)
        }
        return bg
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val r = (Color.red(a) * (1 - t) + Color.red(b) * t).toInt()
        val g = (Color.green(a) * (1 - t) + Color.green(b) * t).toInt()
        val bl = (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt()
        return Color.rgb(r, g, bl)
    }

    private fun setTextPaint(color: Int, attr: Int) {
        paint.color = color
        paint.textSize = textSize
        val bold = (attr and VtScreen.A_BOLD) != 0
        val italic = (attr and VtScreen.A_ITALIC) != 0
        paint.typeface = when {
            bold && italic -> boldItalicTypeface
            bold -> boldTypeface
            italic -> italicTypeface
            else -> normalTypeface
        }
        paint.isUnderlineText = (attr and VtScreen.A_UNDERLINE) != 0
        paint.isStrikeThruText = (attr and VtScreen.A_STRIKE) != 0
        paint.isFakeBoldText = false
    }

    private fun drawCursor(canvas: Canvas) {
        val r = emu.cursorRow
        val c = emu.cursorCol.coerceIn(0, emu.cols - 1)
        val cell = emu.grid.getOrNull(r)?.getOrNull(c)
        val y = r * cellH
        bgPaint.color = fgColor
        canvas.drawRect(c * cellW, y, (c + 1) * cellW, y + cellH, bgPaint)
        val text = cell?.text ?: " "
        if (text.isNotBlank()) {
            setTextPaint(bgColor, 0)
            canvas.drawText(text, c * cellW, y + baseline, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastY = event.y; downX = event.x; downY = event.y
                scrollAccum = 0f; moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = event.y - lastY
                lastY = event.y
                scrollAccum += dy
                val wheel = emu.mouseReporting
                val step = if (wheel) cellH * 3f else cellH
                val steps = (scrollAccum / step).toInt()
                if (steps != 0) {
                    scrollAccum -= steps * step
                    if (wheel) {
                        val col = (event.x / cellW).toInt() + 1
                        val row = (event.y / cellH).toInt() + 1
                        val seq = StringBuilder()
                        repeat(kotlin.math.abs(steps)) { seq.append(emu.wheel(steps > 0, col, row)) }
                        onInput?.invoke(seq.toString())
                    } else {
                        val next = (scrollOffset + steps).coerceIn(0, emu.history.size)
                        if (next != scrollOffset) { scrollOffset = next; invalidate() }
                    }
                    moved = true
                }
                if (kotlin.math.abs(event.y - downY) > cellH || kotlin.math.abs(event.x - downX) > cellW) moved = true
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP && !moved) performClick()
                if (scrollOffset > emu.history.size) scrollOffset = emu.history.size
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
