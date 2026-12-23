package com.example.autoappchartoverlay.analysis

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.example.autoappchartoverlay.overlay.Signal

/** A candle in screen coordinates (y grows downward). */
data class Candle(
    val green: Boolean, val x: Int, val width: Int,
    val high: Int, val low: Int, val bodyTop: Int, val bodyBottom: Int
) {
    val body get() = bodyBottom - bodyTop
    val open get() = if (green) bodyBottom else bodyTop
    val close get() = if (green) bodyTop else bodyBottom
}

/** hits/total: how often the same rule was followed by a candle in its direction, on screen. */
data class Setup(
    val up: Boolean, val name: String, val candle: Candle, val hits: Int, val total: Int,
    /** True when the app's own live record shows this pattern doing no better than chance. */
    val demoted: Boolean = false
) {
    val weak get() = demoted || total < 3 || hits * 2 <= total
}

data class Analysis(
    val signal: Signal, val label: String, val setup: Setup? = null,
    val candles: List<Candle> = emptyList(),
    /** What the still-forming candle looks like right now. It can change until it closes. */
    val live: String = ""
)

object LocalFrameAnalyzer {

    /** Only pixels inside [area] (the user's chart box) are read. */
    fun analyze(frame: Bitmap, area: Rect, mask: Rect?): Analysis {
        val box = Rect(area)
        // The price axis and its coloured tags sit on the right; never read them.
        box.right = minOf(box.right, (frame.width * 0.87f).toInt())
        if (!box.intersect(0, 0, frame.width, frame.height) || box.width() < 60 || box.height() < 60) {
            return Analysis(Signal.NEUTRAL, "Chart box set karo")
        }
        val w = box.width()
        val h = box.height()
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, box.left, box.top, w, h)

        // Longest vertical green/red run per column. Arrows and dashed lines stay short.
        val minRun = maxOf(8, frame.width / 150)
        val color = IntArray(w)
        val start = IntArray(w)
        val end = IntArray(w)
        val hsv = FloatArray(3)
        var dark = 0
        for (x in 0 until w) {
            var runColor = 0
            var runStart = 0
            var best = 0
            for (y in 0..h) {
                var c = 0
                if (y < h && (mask == null || !mask.contains(box.left + x, box.top + y))) {
                    val p = pixels[y * w + x]
                    if (Color.red(p) < 8 && Color.green(p) < 8 && Color.blue(p) < 8) dark++
                    Color.colorToHSV(p, hsv)
                    if (hsv[1] > 0.45f && hsv[2] > 0.35f) {
                        if (hsv[0] in 80f..180f) c = 1
                        else if (hsv[0] >= 340f || hsv[0] <= 15f) c = -1
                    }
                }
                if (c != runColor) {
                    val length = y - runStart
                    if (runColor != 0 && length >= minRun && length > best) {
                        best = length
                        color[x] = runColor
                        start[x] = runStart
                        end[x] = y
                    }
                    runColor = c
                    runStart = y
                }
            }
        }
        if (dark > pixels.size * 0.98f) return Analysis(Signal.PROTECTED, "PROTECTED")

        val candles = ArrayList<Candle>()
        var x = 0
        while (x < w) {
            if (color[x] == 0) {
                x++
                continue
            }
            var stop = x
            while (stop < w && color[stop] == color[x]) stop++
            val width = stop - x
            val tallest = (x until stop).maxOf { end[it] - start[it] }
            // Small-bodied candles show up only as a long thin wick.
            val wickOnly = width >= 2 && tallest >= minRun * 3
            if (width >= maxOf(5, frame.width / 200) || wickOnly) {
                val columns = x until stop
                val high = columns.minOf { start[it] }
                val low = columns.maxOf { end[it] }
                // Body: columns away from the thin centre wick.
                val body = width >= maxOf(5, frame.width / 200)
                val side = x + width / 5
                val middle = (high + low) / 2
                candles.add(
                    Candle(
                        color[x] > 0, box.left + x + width / 2, width,
                        box.top + high, box.top + low,
                        box.top + if (body) start[side] else middle,
                        box.top + if (body) end[side] else middle
                    )
                )
            }
            x = stop
        }
        dropAxisLabels(candles)
        fillSmallCandles(frame, box, mask, candles)
        if (candles.size < 5) return Analysis(Signal.NEUTRAL, "Candles nahi mili")

        // Each candle opens near the previous close. Big jumps mean something else was read.
        val recent = candles.takeLast(15)
        val usual = recent.map { it.low - it.high }.average().coerceAtLeast(4.0)
        val jumps = recent.zipWithNext().count { (a, b) -> kotlin.math.abs(b.open - a.close) > usual * 1.5 }
        if (jumps >= 2) return Analysis(Signal.NEUTRAL, "ERROR: candles sahi se nahi padhi ja rahi")

        val forming = candles.last()
        val shape = match(candles, candles.lastIndex)
        // Net move over the last 20 candles; screen y is smaller when price is higher.
        val window = candles.takeLast(20)
        val size = window.map { it.low - it.high }.average()
        val rise = window.first().close - window.last().close
        val trend = when {
            rise < -size * 2 -> "TREND: ▼ GIR raha (Short girne par kamata, palta to nuksan)"
            rise > size * 2 -> "TREND: ▲ CHADH raha (Long chadhne par kamata, palta to nuksan)"
            else -> "TREND: side me, saaf disha nahi"
        }
        val live = "$trend\nLIVE candle: " + (if (forming.green) "hari" else "laal") +
            (shape?.let { ", ${it.second} ban raha (pakka nahi)" } ?: "")

        // The rightmost candle is still forming, so rules use closed candles only.
        val closed = candles.dropLast(1)
        val found = match(closed, closed.lastIndex)
            ?: return Analysis(Signal.NEUTRAL, "Koi pattern nahi", null, candles, live)
        var hits = 0
        var total = 0
        for (i in 3 until closed.lastIndex) {
            val past = match(closed, i) ?: continue
            if (past.first != found.first || past.second != found.second) continue
            total++
            if (closed[i + 1].green == past.first) hits++
        }
        val setup = Setup(found.first, found.second, closed.last(), hits, total)
        return Analysis(if (found.first) Signal.UP else Signal.DOWN, found.second, setup, candles, live)
    }

    /** Price-axis tags are much wider than candles; they are not candles. */
    private fun dropAxisLabels(candles: ArrayList<Candle>) {
        if (candles.size < 5) return
        val bodies = candles.map { it.width }.filter { it >= 5 }.sorted()
        if (bodies.isEmpty()) return
        val width = bodies[bodies.size / 2]
        candles.removeAll { it.width > width * 1.8f }
    }

    /** Candles sit on an even grid; look for tiny ones in the empty slots. */
    private fun fillSmallCandles(frame: Bitmap, box: Rect, mask: Rect?, candles: ArrayList<Candle>) {
        if (candles.size < 5) return
        val gaps = candles.zipWithNext { a, b -> b.x - a.x }.sorted()
        val pitch = gaps[gaps.size / 2]
        if (pitch < 6) return
        val hsv = FloatArray(3)
        fun colorAt(x: Int, y: Int): Int {
            if (mask != null && mask.contains(x, y)) return 0
            Color.colorToHSV(frame.getPixel(x, y), hsv)
            if (hsv[1] <= 0.3f || hsv[2] <= 0.35f) return 0
            return if (hsv[0] in 80f..180f) 1 else if (hsv[0] >= 340f || hsv[0] <= 15f) -1 else 0
        }
        val extra = ArrayList<Candle>()
        // Also look just past the last candle: a tiny forming candle is easy to miss.
        val last = candles.last()
        val pairs = candles.zipWithNext() + (last to last.copy(x = last.x + pitch * 3))
        for ((a, b) in pairs) {
            val slots = Math.round((b.x - a.x).toFloat() / pitch)
            // Very wide holes are not missing candles.
            if (slots < 2 || slots > 6) continue
            for (k in 1 until slots) {
                val cx = a.x + (b.x - a.x) * k / slots
                val top = maxOf(box.top, minOf(a.high, b.high) - pitch * 2)
                val bottom = minOf(box.bottom, maxOf(a.low, b.low) + pitch * 2)
                var bestColor = 0
                var bestTop = 0
                var bestBottom = 0
                for (x in maxOf(box.left, cx - 3)..minOf(box.right - 1, cx + 3)) {
                    var run = 0
                    var start = top
                    for (y in top..bottom) {
                        val c = if (y < bottom) colorAt(x, y) else 0
                        if (c != run) {
                            if (run != 0 && y - start >= 6 && y - start > bestBottom - bestTop) {
                                bestColor = run
                                bestTop = start
                                bestBottom = y
                            }
                            run = c
                            start = y
                        }
                    }
                }
                if (bestColor != 0) {
                    val middle = (bestTop + bestBottom) / 2
                    extra.add(Candle(bestColor > 0, cx, a.width, bestTop, bestBottom, middle, middle))
                }
            }
        }
        candles.addAll(extra)
        candles.sortBy { it.x }
    }

    /** Returns (bullish, pattern name) for the pattern completed at [i]. */
    private fun match(c: List<Candle>, i: Int): Pair<Boolean, String>? {
        if (i < 3) return null
        val a = c[i]
        val b = c[i - 1]
        val lowerWick = a.low - a.bodyBottom
        val upperWick = a.bodyTop - a.high
        val redsBefore = !c[i - 1].green && !c[i - 2].green
        val greensBefore = c[i - 1].green && c[i - 2].green
        return when {
            a.green && !b.green && a.close < b.open && a.body > b.body -> true to "Bullish engulfing"
            !a.green && b.green && a.close > b.open && a.body > b.body -> false to "Bearish engulfing"
            redsBefore && lowerWick > a.body * 2 && upperWick < a.body -> true to "Hammer"
            greensBefore && upperWick > a.body * 2 && lowerWick < a.body -> false to "Shooting star"
            a.green && b.green && c[i - 2].green && !c[i - 3].green -> true to "3 green"
            !a.green && !b.green && !c[i - 2].green && c[i - 3].green -> false to "3 red"
            else -> null
        }
    }
}
