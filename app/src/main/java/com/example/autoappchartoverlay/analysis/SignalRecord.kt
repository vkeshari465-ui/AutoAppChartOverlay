package com.example.autoappchartoverlay.analysis

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keeps a live score of markers: did the next candle close in the marked direction? */
class SignalRecord(context: Context) {
    private val prefs = context.getSharedPreferences("signal_record", Context.MODE_PRIVATE)

    private data class Pending(val bucket: Long, val minutes: Int, val up: Boolean, val name: String)
    private var pending: Pending? = null
    private var shape = ""
    private val log = File(context.filesDir, "signals.csv")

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
                val hit = candles[candles.size - 2].green == it.up
                add(it.name, hit)
                write(it, hit)
                pending = null
            }
        }
        if (pending == null && setup != null) {
            pending = Pending(bucket, minutes, setup.up, setup.name)
            shape = describe(candles.dropLast(1).takeLast(12))
        }
    }

    /** Forget the open marker, e.g. when the trading app is left and the coin may change. */
    fun drop() {
        pending = null
    }

    /** Learned from live results: enough samples and still no better than a coin toss. */
    fun demoted(name: String): Boolean {
        val (hits, total) = score(name)
        return total >= 20 && hits * 100 <= total * 52
    }

    fun score(name: String): Pair<Int, Int> {
        val parts = prefs.getString(name, "0,0").orEmpty().split(",")
        return parts[0].toInt() to parts[1].toInt()
    }

    /** Candle shapes relative to the average range, so no prices or account data are stored. */
    private fun describe(candles: List<Candle>): String {
        val unit = candles.map { it.low - it.high }.average().coerceAtLeast(1.0)
        val base = candles.first().open
        fun level(y: Int) = "%.1f".format(Locale.US, (base - y) / unit)
        return candles.joinToString(";") { "${level(it.open)} ${level(it.high)} ${level(it.low)} ${level(it.close)}" }
    }

    private fun write(p: Pending, hit: Boolean) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val line = "$time,${p.minutes},${p.name},${if (p.up) "UP" else "DOWN"},${if (hit) 1 else 0},$shape"
        val lines = if (log.exists()) log.readLines() else emptyList()
        log.writeText((lines.takeLast(499) + line).joinToString("\n"))
    }

    fun export(): String =
        if (log.exists()) "time,minutes,pattern,side,hit,candles(open high low close)\n" + log.readText() else ""

    private fun add(name: String, hit: Boolean) {
        val (hits, total) = score(name)
        prefs.edit().putString(name, "${hits + if (hit) 1 else 0},${total + 1}").apply()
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

    fun clear() {
        prefs.edit().clear().apply()
        log.delete()
    }
}
