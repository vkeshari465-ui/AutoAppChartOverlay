package com.example.autoappchartoverlay.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import com.example.autoappchartoverlay.analysis.Setup

private fun fullScreenParams(flags: Int) = WindowManager.LayoutParams(
    WindowManager.LayoutParams.MATCH_PARENT,
    WindowManager.LayoutParams.MATCH_PARENT,
    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
    flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
    PixelFormat.TRANSLUCENT
).apply {
    gravity = Gravity.TOP or Gravity.START
    if (Build.VERSION.SDK_INT >= 28) {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
}

/** Draws a marker on the pattern candle. Touches pass through to the trading app. */
class CandleMarker(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var setup: Setup? = null

    private val view = object : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val origin = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            val s = setup ?: return
            getLocationOnScreen(origin)
            val d = resources.displayMetrics.density
            val cx = (s.candle.x - origin[0]).toFloat()
            val top = (s.candle.high - origin[1]).toFloat()
            val bottom = (s.candle.low - origin[1]).toFloat()
            // Blue is ignored by the analyzer.
            val weak = s.weak
            // Blue and grey are both ignored by the analyzer.
            val color = if (weak) Color.rgb(125, 125, 135) else Color.rgb(46, 100, 250)
            paint.color = color
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2 * d
            canvas.drawRoundRect(
                cx - s.candle.width * 0.6f - d, top - 3 * d,
                cx + s.candle.width * 0.6f + d, bottom + 3 * d, 3 * d, 3 * d, paint
            )
            paint.style = Paint.Style.FILL
            paint.textSize = 12 * d
            paint.textAlign = Paint.Align.CENTER
            paint.isFakeBoldText = true
            // Keep the label on screen for candles near either edge.
            val half = 50 * d
            val textX = cx.coerceIn(half, maxOf(half, width - half))
            // Over the pale volume bars, which the analyzer ignores.
            val y = labelY - origin[1] - 8 * d
            val text = (if (s.up) "▲ UP" else "▼ DOWN") + if (weak) " ?" else " setup"
            val wide = paint.measureText(text) / 2 + 5 * d
            // Solid tag so the label stays readable over candles.
            paint.color = color
            canvas.drawRoundRect(textX - wide, y - 13 * d, textX + wide, y + 5 * d, 5 * d, 5 * d, paint)
            paint.color = Color.WHITE
            canvas.drawText(text, textX, y, paint)
        }
    }
    private var attached = false

    private var labelY = 0

    /** [chartBottom] is where the tag goes, so it never hides candles. */
    fun show(newSetup: Setup?, chartBottom: Int) {
        setup = newSetup
        labelY = chartBottom
        if (!attached) {
            val params = fullScreenParams(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            // Android 12+ passes touches through only when alpha is at most 0.8.
            params.alpha = 0.8f
            attached = runCatching { windowManager.addView(view, params) }.isSuccess
        }
        view.invalidate()
    }

    fun hide() {
        if (attached) runCatching { windowManager.removeView(view) }
        attached = false
    }
}

/** Lets the user drag a box around the chart. Drag top half to set top-left, bottom half for bottom-right. */
class AreaSelector(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var view: View? = null
    val isOpen get() = view != null

    @SuppressLint("ClickableViewAccessibility")
    fun open(current: Rect, onSaved: (Rect) -> Unit) {
        if (view != null) return
        val box = Rect(current)
        val d = context.resources.displayMetrics.density
        val selector = object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            private val origin = IntArray(2)
            private var mode = 0

            override fun onDraw(canvas: Canvas) {
                getLocationOnScreen(origin)
                canvas.drawColor(Color.argb(60, 0, 0, 0))
                val l = (box.left - origin[0]).toFloat()
                val t = (box.top - origin[1]).toFloat()
                val r = (box.right - origin[0]).toFloat()
                val b = (box.bottom - origin[1]).toFloat()
                paint.color = Color.rgb(46, 144, 250)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3 * d
                canvas.drawRect(l, t, r, b, paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(l, t, 14 * d, paint)
                canvas.drawCircle(r, b, 14 * d, paint)
                canvas.drawRect(width / 2f - 90 * d, height - 130 * d, width / 2f + 90 * d, height - 80 * d, paint)
                paint.color = Color.WHITE
                paint.textSize = 16 * d
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText("SAVE CHART BOX", width / 2f, height - 99 * d, paint)
                canvas.drawText("Sirf candles box me rakho", width / 2f, height - 145 * d, paint)
            }

            override fun onTouchEvent(event: MotionEvent): Boolean {
                val x = event.rawX.toInt()
                val y = event.rawY.toInt()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        mode = if (event.y > height - 130 * d && event.y < height - 80 * d) {
                            3
                        } else {
                            val toTop = Math.hypot((x - box.left).toDouble(), (y - box.top).toDouble())
                            val toBottom = Math.hypot((x - box.right).toDouble(), (y - box.bottom).toDouble())
                            if (toTop < toBottom) 1 else 2
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (mode == 1) {
                            box.left = x.coerceAtMost(box.right - 100)
                            box.top = y.coerceAtMost(box.bottom - 100)
                        } else if (mode == 2) {
                            box.right = x.coerceAtLeast(box.left + 100)
                            box.bottom = y.coerceAtLeast(box.top + 100)
                        }
                        invalidate()
                    }
                    MotionEvent.ACTION_UP -> if (mode == 3) {
                        close()
                        onSaved(box)
                    }
                }
                return true
            }
        }
        if (runCatching { windowManager.addView(selector, fullScreenParams(0)) }.isSuccess) view = selector
    }

    fun close() {
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
    }
}
