package com.example.autoappchartoverlay.position

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Small live window: profit, exit level and alerts, refreshed every second. */
class ExitPopup(private val context: Context) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val store = PositionStore(context)
    private val density = context.resources.displayMetrics.density
    private var view: TextView? = null

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = (4 * density).toInt()
        y = (30 * density).toInt()
    }

    /** Runs until cancelled. */
    suspend fun run() {
        var tracked: Position? = null
        var plan: ExitPlan? = null
        var swing = 0.0
        var swingAt = 0L
        var lastGood = 0L
        var alerted = false
        while (true) {
            val position = store.load()
            if (position != tracked) {
                tracked = position
                plan = position?.let { ExitPlan(it) }
                swingAt = 0L
                lastGood = 0L
                alerted = false
            }
            if (position == null) {
                hide()
                delay(1000)
                continue
            }
            val started = SystemClock.elapsedRealtime()
            if (swingAt == 0L || started - swingAt > 30_000L) {
                withContext(Dispatchers.IO) { fetchSwing(position.coin) }?.let {
                    swing = it
                    swingAt = started
                }
            }
            val price = withContext(Dispatchers.IO) { fetchPrice(position.coin) }
            val current = plan ?: continue
            if (price == null || swingAt == 0L) {
                if (lastGood == 0L || SystemClock.elapsedRealtime() - lastGood > 3000L) {
                    show("LIVE PRICE NAHI MIL RAHA\n${position.coin}: exchange app dekho", AMBER)
                }
            } else {
                lastGood = SystemClock.elapsedRealtime()
                val s = current.update(price, swing)
                val head = if (s.hit) "⚠ ABHI EXIT SOCHO" else if (s.profit >= 0) "PROFIT" else "LOSS"
                val line = if (position.long) "neeche" else "upar"
                show(
                    "$head  ₹%.0f\nAbhi: %s\nExit: %s se $line\nWahan: ₹%.0f\nLiquidation ~%s".format(
                        Locale.US, s.profit, number(price), number(s.exit), s.locked, number(s.liquidation)
                    ),
                    if (s.hit) RED else if (s.profit >= 0) DARK_GREEN else GREY
                )
                if (s.hit && !alerted) vibrate()
                alerted = s.hit
            }
            delay((1000L - (SystemClock.elapsedRealtime() - started)).coerceAtLeast(200L))
        }
    }

    private fun number(value: Double) =
        if (value >= 100) "%.1f".format(Locale.US, value) else "%.5f".format(Locale.US, value)

    private fun get(url: String): String? = try {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = 2000
        connection.readTimeout = 2000
        try {
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    private fun fetchPrice(coin: String): Double? = runCatching {
        val text = get("https://fapi.binance.com/fapi/v1/ticker/price?symbol=${coin}USDT") ?: return null
        org.json.JSONObject(text).getString("price").toDouble()
    }.getOrNull()

    /** Average high-low of the last 15 one-minute futures candles. */
    private fun fetchSwing(coin: String): Double? = runCatching {
        val text = get("https://fapi.binance.com/fapi/v1/klines?symbol=${coin}USDT&interval=1m&limit=15")
            ?: return null
        val rows = JSONArray(text)
        (0 until rows.length()).map {
            val row = rows.getJSONArray(it)
            row.getString(2).toDouble() - row.getString(3).toDouble()
        }.average()
    }.getOrNull()

    private fun vibrate() {
        @Suppress("DEPRECATION")
        val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun show(text: String, color: Int) {
        val popup = view ?: TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 11f
            val pad = (8 * density).toInt()
            setPadding(pad, pad, pad, pad)
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startY = 0
            setOnTouchListener { v, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                    // x is measured from the right edge.
                    params.x = startX - (event.rawX - downX).toInt()
                    params.y = startY + (event.rawY - downY).toInt()
                    windowManager.updateViewLayout(v, params)
                }
                true
            }
        }.also { created ->
            if (runCatching { windowManager.addView(created, params) }.isFailure) return
            view = created
        }
        popup.text = text
        popup.background = GradientDrawable().apply {
            setColor(Color.argb(190, Color.red(color), Color.green(color), Color.blue(color)))
            cornerRadius = 12 * density
        }
    }

    fun hide() {
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
    }

    private companion object {
        val RED = Color.rgb(198, 40, 40)
        val DARK_GREEN = Color.rgb(16, 70, 40)
        val GREY = Color.rgb(52, 64, 84)
        val AMBER = Color.rgb(160, 100, 0)
    }
}
