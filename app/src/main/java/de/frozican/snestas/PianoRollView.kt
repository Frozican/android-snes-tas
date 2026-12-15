package de.frozican.snestas

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Piano roll: columns = frames, rows = 12 buttons.
 * Tap/drag on cells toggles/paints inputs. Tap header row = seek to frame.
 * Drag with two fingers (or drag on header) scrolls. Playhead follows current frame.
 */
class PianoRollView(ctx: Context) : View(ctx) {
    var movie: Movie? = null
    var currentFrame: Int = 0
        set(v) { field = v; if (follow) ensureVisible(v); invalidate() }
    var follow: Boolean = true
    var onEdit: ((frame: Int) -> Unit)? = null
    var onSeek: ((frame: Int) -> Unit)? = null

    var cell: Float = 34f          // px, zoomable
    private val labelW = 86f
    private val headerH = 44f
    private var scrollX = 0f       // px scrolled in frame area
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var paintValue: Boolean? = null
    private var lastCell: Pair<Int, Int>? = null
    private var downX = 0f; private var downY = 0f; private var moved = false
    private var scrollDrag = false

    private fun rowH(): Float = max(26f, (height - headerH) / 12f)
    fun zoom(f: Float) { cell = (cell * f).coerceIn(12f, 90f); invalidate() }
    fun ensureVisible(frame: Int) {
        val x = frame * cell
        val viewW = width - labelW
        if (x < scrollX) scrollX = x
        if (x > scrollX + viewW - cell * 2) scrollX = x - viewW + cell * 3
        if (scrollX < 0) scrollX = 0f
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.drawColor(Color.rgb(24, 24, 32))
        val m = movie ?: return
        val rh = rowH()
        val firstFrame = (scrollX / cell).toInt().coerceAtLeast(0)
        val cols = ((width - labelW) / cell).toInt() + 2
        // rows + labels
        for (r in 0..11) {
            val y = headerH + r * rh
            paint.color = if (r % 2 == 0) Color.rgb(32, 32, 42) else Color.rgb(28, 28, 38)
            c.drawRect(0f, y, width.toFloat(), y + rh, paint)
            paint.color = Color.rgb(230, 230, 240); paint.textSize = rh * 0.52f
            c.drawText(BUTTON_SHORT[r], 8f, y + rh * 0.72f, paint)
        }
        // header + cells
        paint.textSize = 26f
        for (i in 0 until cols) {
            val f = firstFrame + i
            val x = labelW + f * cell - scrollX
            if (x > width) break
            // grid
            paint.color = if (f % 60 == 0) Color.rgb(90, 90, 120) else Color.rgb(52, 52, 66)
            c.drawLine(x, headerH, x, height.toFloat(), paint)
            if (f % 10 == 0 && cell >= 20f) {
                paint.color = Color.rgb(170, 170, 190)
                c.drawText(f.toString(), x + 2f, headerH - 12f, paint)
            }
            if (f == currentFrame) {
                paint.color = Color.argb(70, 255, 210, 60)
                c.drawRect(x, 0f, x + cell, height.toFloat(), paint)
            }
            val v = m.get(f)
            if (v != 0) for (r in 0..11) if (v shr r and 1 == 1) {
                val y = headerH + r * rh
                paint.color = Color.rgb(255, 140, 40)
                c.drawRoundRect(x + 2f, y + 3f, x + cell - 2f, y + rh - 3f, 6f, 6f, paint)
            }
        }
        // playhead line
        val px = labelW + currentFrame * cell - scrollX
        paint.color = Color.rgb(255, 210, 60); paint.strokeWidth = 3f
        c.drawLine(px, 0f, px, height.toFloat(), paint); paint.strokeWidth = 1f
        paint.color = Color.rgb(120, 120, 140)
        c.drawLine(0f, headerH, width.toFloat(), headerH, paint)
        c.drawLine(labelW, 0f, labelW, height.toFloat(), paint)
    }

    private fun frameAt(x: Float): Int = ((x - labelW + scrollX) / cell).toInt()
    private fun rowAt(y: Float): Int = ((y - headerH) / rowH()).toInt()

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val m = movie ?: return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; moved = false
                scrollDrag = e.y < headerH || e.x < labelW
                if (!scrollDrag) {
                    val f = frameAt(e.x); val r = rowAt(e.y)
                    if (f >= 0 && r in 0..11) {
                        val nowOn = m.get(f) shr r and 1 == 0
                        paintValue = nowOn; lastCell = f to r
                        m.set(f, if (nowOn) m.get(f) or (1 shl r) else m.get(f) and (1 shl r).inv())
                        onEdit?.invoke(f); invalidate()
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(e.x - downX) + kotlin.math.abs(e.y - downY) > 18f) moved = true
                if (scrollDrag || e.pointerCount > 1) {
                    scrollX = max(0f, scrollX - (e.x - downX)); downX = e.x; invalidate()
                } else if (paintValue != null) {
                    val f = frameAt(e.x); val r = rowAt(e.y)
                    if (f >= 0 && r in 0..11 && (f to r) != lastCell) {
                        lastCell = f to r
                        m.set(f, if (paintValue!!) m.get(f) or (1 shl r)
                                 else m.get(f) and (1 shl r).inv())
                        onEdit?.invoke(f); invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (scrollDrag && !moved && e.y < headerH && e.x >= labelW) {
                    val f = frameAt(e.x); if (f >= 0) onSeek?.invoke(f)
                }
                paintValue = null; lastCell = null; scrollDrag = false
            }
            MotionEvent.ACTION_CANCEL -> { paintValue = null; scrollDrag = false }
        }
        return true
    }
}
