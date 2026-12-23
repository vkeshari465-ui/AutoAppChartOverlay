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
    NEUTRAL("•", Color.rgb(97, 97, 97)),
    PROTECTED("!", Color.rgb(196, 122, 0))
}

class ArrowOverlayController(
    private val context: Context,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit
) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density
    private var view: TextView? = null
    private var signal = Signal.NEUTRAL
    private val place = context.getSharedPreferences("pill_position", Context.MODE_PRIVATE)

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = (8 * density).toInt()
        // Top of screen, so the chart's timeframe label stays readable.
        y = (34 * density).toInt()
    }

    init {
        // Reopen where the user last dragged it.
        params.x = place.getInt("x", params.x)
        params.y = place.getInt("y", params.y)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (view != null) return
        val pill = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            maxLines = 11
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { onTap() }
            setOnLongClickListener { onLongPress(); true }
            elevation = 8 * density
        }
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        val longPress = Runnable { if (!dragging) { dragging = true; pill.performLongClick() } }
        pill.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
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
                    if (!dragging) v.performClick()
                    else place.edit().putInt("x", params.x).putInt("y", params.y).apply()
                }
                MotionEvent.ACTION_CANCEL -> v.removeCallbacks(longPress)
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
        view?.let { windowManager.removeView(it) }
        view = null
    }

    fun update(newSignal: Signal, status: String) {
        signal = newSignal
        showMessage(status)
    }

    fun showMessage(status: String) {
        val pill = view ?: return
        pill.text = "${signal.symbol}  ${status.take(320)}"
        pill.background = GradientDrawable().apply {
            setColor(signal.color)
            cornerRadius = 18 * density
            setStroke(dp(2), Color.argb(90, 255, 255, 255))
        }
    }

    /** Screen area covered by the pill, so analysis does not read its own colors. */
    fun bounds(): Rect? {
        val pill = view ?: return null
        if (pill.width == 0) return null
        val location = IntArray(2)
        pill.getLocationOnScreen(location)
        val pad = dp(24)
        return Rect(
            location[0] - pad, location[1] - pad,
            location[0] + pill.width + pad, location[1] + pill.height + pad
        )
    }

    private fun dp(value: Int) = (value * density).toInt()
}
