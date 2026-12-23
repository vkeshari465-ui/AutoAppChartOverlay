package com.example.autoappchartoverlay.analysis

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.example.autoappchartoverlay.overlay.Signal

object LocalFrameAnalyzer {

    data class Analysis(val signal: Signal, val label: String)

    private data class Candle(val color: Int, var pixels: Int, var sumY: Long, var width: Int)

    private const val NONE = 0
    private const val GREEN = 1
    private const val RED = -1

    fun analyze(frame: Bitmap, mask: Rect?): Analysis {
        // Region of interest: right part of a typical chart, excluding price axis and buttons.
        val left = (frame.width * 0.40f).toInt()
        val right = (frame.width * 0.86f).toInt()
        val top = (frame.height * 0.18f).toInt()
        val bottom = (frame.height * 0.72f).toInt()
        val w = right - left
        val h = bottom - top
        if (w < 20 || h < 20) return Analysis(Signal.NEUTRAL, "No chart")

        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, left, top, w, h)

        val colors = IntArray(w)
        val counts = IntArray(w)
        val sums = LongArray(w)
        var dark = 0
        var sampled = 0
        var colored = 0
        val hsv = FloatArray(3)

        for (x in 0 until w) {
            var green = 0
            var red = 0
            var greenY = 0L
            var redY = 0L
            var y = 0
            while (y < h) {
                if (mask == null || !mask.contains(left + x, top + y)) {
                    val p = pixels[y * w + x]
                    sampled++
                    if (Color.red(p) < 8 && Color.green(p) < 8 && Color.blue(p) < 8) {
                        dark++
                    } else {
                        Color.colorToHSV(p, hsv)
                        if (hsv[1] > 0.45f && hsv[2] > 0.35f) {
                            if (hsv[0] in 80f..180f) {
                                green++
                                greenY += y.toLong()
                            } else if (hsv[0] >= 340f || hsv[0] <= 15f) {
                                red++
                                redY += y.toLong()
                            }
                        }
                    }
                }
                y += 2
            }
            colored += green + red
            // Ignore thin horizontal lines: a candle column needs some height.
            val minimum = maxOf(5, h / 200)
            if (green >= minimum && green > red) {
                colors[x] = GREEN
                counts[x] = green
                sums[x] = greenY
            } else if (red >= minimum) {
                colors[x] = RED
                counts[x] = red
                sums[x] = redY
            }
        }

        if (sampled > 0 && dark.toFloat() / sampled > 0.98f && colored < sampled / 2000) {
            return Analysis(Signal.PROTECTED, "PROTECTED")
        }

        // Group adjacent same-color columns into candles, newest (rightmost) first.
        val candles = ArrayList<Candle>()
        var current: Candle? = null
        var x = w - 1
        while (x >= 0 && candles.size < 5) {
            val color = colors[x]
            val open = current
            if (open != null && color != open.color) {
                if (open.width >= 2) candles.add(open)
                current = null
            }
            if (color != NONE) {
                val c = current ?: Candle(color, 0, 0L, 0).also { current = it }
                c.pixels += counts[x]
                c.sumY += sums[x]
                c.width++
            }
            x--
        }
        current?.let { if (it.width >= 2 && candles.size < 5) candles.add(it) }

        if (candles.size < 2) return Analysis(Signal.NEUTRAL, "No candles")

        // Weighted color score (newest counts most) plus vertical movement of candle centres.
        var score = 0f
        var total = 0f
        candles.forEachIndexed { index, candle ->
            val weight = (candles.size - index).toFloat()
            score += weight * candle.color
            total += weight
        }
        score /= total
        val newest = candles.first()
        val oldest = candles.last()
        val rise = (oldest.sumY.toFloat() / oldest.pixels) - (newest.sumY.toFloat() / newest.pixels)
        val drift = if (rise > h * 0.02f) 0.25f else if (rise < -h * 0.02f) -0.25f else 0f
        val momentum = score + drift

        return when {
            momentum > 0.35f && newest.color == GREEN -> Analysis(Signal.UP, "Local UP")
            momentum < -0.35f && newest.color == RED -> Analysis(Signal.DOWN, "Local DOWN")
            else -> Analysis(Signal.NEUTRAL, "Mixed")
        }
    }
}
