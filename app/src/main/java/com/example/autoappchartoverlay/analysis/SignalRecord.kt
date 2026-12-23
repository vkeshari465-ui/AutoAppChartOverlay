package com.example.autoappchartoverlay.analysis

import android.content.Context

/** Keeps a live score of markers: did the next candle close in the marked direction? */
class SignalRecord(context: Context) {
    private val prefs = context.getSharedPreferences("signal_record", Context.MODE_PRIVATE)

    private data class Pending(val bucket: Long, val minutes: Int, val up: Boolean, val name: String)
    private var pending: Pending? = null

    /** Call on every analysis. [candles] includes the forming candle at the end. */
    fun observe(setup: Setup?, candles: List<Candle>, minutes: Int) {
        val seconds = System.currentTimeMillis() / 1000L
        val period = minutes * 60L
        val bucket = seconds / period
        // Give the chart a few seconds to draw the new candle.
        if (seconds % period < 8 || candles.size < 2) return
        pending?.let {
            if (it.minutes != minutes || bucket > it.bucket + 1) {
                pending = null
            } else if (bucket == it.bucket + 1) {
                add(it.name, candles[candles.size - 2].green == it.up)
                pending = null
            }
        }
        if (pending == null && setup != null) pending = Pending(bucket, minutes, setup.up, setup.name)
    }

    /** Forget the open marker, e.g. when the trading app is left and the coin may change. */
    fun drop() {
        pending = null
    }

    private fun add(name: String, hit: Boolean) {
        val (hits, total) = score(name)
        prefs.edit().putString(name, "${hits + if (hit) 1 else 0},${total + 1}").apply()
    }

    private fun score(name: String): Pair<Int, Int> {
        val parts = prefs.getString(name, "0,0").orEmpty().split(",")
        return parts[0].toInt() to parts[1].toInt()
    }

    fun summary(): String {
        val names = prefs.all.keys.sorted()
        if (names.isEmpty()) return "Abhi koi record nahi. Overlay chalne do."
        var allHits = 0
        var all = 0
        val lines = names.map {
            val (hits, total) = score(it)
            allHits += hits
            all += total
            "$it: $total me $hits sahi (${hits * 100 / total}%)"
        }
        val verdict = if (all < 30) "30 se kam nishaan: abhi kuch kehna jaldi hai."
        else "Sikka uchhaalne jaisa 50% hota hai. Fees ke baad isse kaafi upar chahiye."
        return "Total: $all me $allHits sahi (${allHits * 100 / all}%)\n" +
            lines.joinToString("\n") + "\n" + verdict
    }

    fun clear() = prefs.edit().clear().apply()
}
