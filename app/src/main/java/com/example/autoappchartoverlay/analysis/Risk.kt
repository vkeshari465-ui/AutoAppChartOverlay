package com.example.autoappchartoverlay.analysis

/** Plain-language warnings from the visible candles. Screen coordinates: smaller y = higher price. */
object Risk {
    fun check(candles: List<Candle>, setup: Setup?, leverage: Int?): List<String> {
        val out = ArrayList<String>()
        if (leverage != null && leverage >= 5) {
            out.add("${leverage}x: ~${100 / leverage}% ulta = margin khatam")
        }
        if (candles.size < 12) return out
        val recent = candles.takeLast(5).map { it.low - it.high }.average()
        val usual = candles.map { it.low - it.high }.average()
        if (recent > usual * 1.5) out.add("Tez utaar-chadhav")
        if (setup != null) {
            val past = candles.takeLast(20)
            // Positive when price has risen across the recent candles.
            val rise = past.first().close - past.last().close
            if (setup.up && rise < -usual) out.add("Girte trend ke khilaf")
            if (!setup.up && rise > usual) out.add("Chadhte trend ke khilaf")
            val price = candles.last().close
            if (setup.up && price - candles.minOf { it.high } < usual) out.add("Upar resistance paas")
            if (!setup.up && candles.maxOf { it.low } - price < usual) out.add("Neeche support paas")
            if (setup.total < 5) out.add("Itihaas bahut kam")
            else if (setup.hits * 2 <= setup.total) out.add("Pattern aksar fail hua")
        }
        return out
    }
}
