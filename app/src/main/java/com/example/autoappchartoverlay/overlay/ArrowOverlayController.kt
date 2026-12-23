package com.example.autoappchartoverlay.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

enum class Signal(val symbol: String, val color: Int) {
    UP("↑", Color.rgb(27, 140, 60)),
    DOWN("↓", Color.rgb(198, 40, 40)),
    NEUTRAL("•", Color.rgb(52, 64, 84)),
    PROTECTED("!", Color.rgb(196, 122, 0))
}

/** A small see-through pill. Tap for details, long press for the AI check. */
class ArrowOverlayController(
    private val context: Context,
    private val onLongPress: () -> Unit
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private var view: TextView? = null
    private var signal = Signal.NEUTRAL
    private var summary = ""
    private var detail = ""
    private var expanded = false
    private var dragging = false
    private val collapse = Runnable {
        expanded = false
        render()
    }
    private val place = context.getSharedPreferences("pill_position", Context.MODE_PRIVATE)

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = place.getInt("x", dp(8))
        y = place.getInt("y", dp(34))
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (view != null) return
        val pill = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            setShadowLayer(3f, 0f, 1f, Color.BLACK)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var held = false
        val longPress = Runnable {
            held = true
            onLongPress()
        }
        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    held = false
                    v.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) {
                        dragging = true
                        v.removeCallbacks(longPress)
                    }
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        windowManager.updateViewLayout(v, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    if (dragging) {
                        place.edit().putInt("x", params.x).putInt("y", params.y).apply()
                    } else if (!held) {
                        expanded = !expanded
                        v.removeCallbacks(collapse)
                        if (expanded) v.postDelayed(collapse, 6000L)
                        render()
                    }
                    dragging = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPress)
                    dragging = false
                }
            }
            true
        }
        try {
            windowManager.addView(pill, params)
            view = pill
        } catch (e: RuntimeException) {
            // Overlay permission was revoked.
            view = null
        }
    }

    fun hide() {
        view?.let {
            it.removeCallbacks(collapse)
            windowManager.removeView(it)
        }
        view = null
        expanded = false
    }

    fun update(newSignal: Signal, newSummary: String, newDetail: String = "") {
        signal = newSignal
        summary = newSummary
        detail = newDetail
        render()
    }

    fun showMessage(message: String) = update(signal, message.take(160))

    private fun render() {
        val pill = view ?: return
        val text = if (expanded && detail.isNotEmpty()) detail else summary
        pill.text = "${signal.symbol} ${text.take(360)}"
        pill.background = GradientDrawable().apply {
            // See-through, so the chart stays visible behind it.
            val alpha = if (expanded) 215 else 160
            setColor(Color.argb(alpha, Color.red(signal.color), Color.green(signal.color), Color.blue(signal.color)))
            cornerRadius = 10 * density
        }
    }

    /** Move back to the top of the screen if the pill is sitting on the chart. */
    fun keepClearOf(chart: Rect) {
        val pill = view ?: return
        if (dragging || expanded || pill.height == 0) return
        val location = IntArray(2)
        pill.getLocationOnScreen(location)
        if (location[1] + pill.height > chart.top && location[1] < chart.bottom) {
            params.y = dp(34)
            windowManager.updateViewLayout(pill, params)
            place.edit().putInt("y", params.y).apply()
        }
    }

    /** Screen area covered by the pill, so analysis does not read its own colors. */
    fun bounds(): Rect? {
        val pill = view ?: return null
        if (pill.width == 0) return null
        val location = IntArray(2)
        pill.getLocationOnScreen(location)
        val pad = dp(4)
        return Rect(
            location[0] - pad, location[1] - pad,
            location[0] + pill.width + pad, location[1] + pill.height + pad
        )
    }

    private fun dp(value: Int) = (value * density).toInt()
}
