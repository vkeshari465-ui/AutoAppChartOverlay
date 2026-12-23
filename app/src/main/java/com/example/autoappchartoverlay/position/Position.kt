package com.example.autoappchartoverlay.position

import android.content.Context

/** The open trade the user typed in. The app never places or closes orders. */
data class Position(val coin: String, val long: Boolean, val entry: Double, val margin: Double, val leverage: Double)

class PositionStore(context: Context) {
    private val prefs = context.getSharedPreferences("position", Context.MODE_PRIVATE)

    fun load(): Position? {
        val p = prefs.getString("value", null)?.split("|") ?: return null
        if (p.size != 5) return null
        return Position(p[0], p[1].toBoolean(), p[2].toDouble(), p[3].toDouble(), p[4].toDouble())
    }

    fun save(p: Position) = prefs.edit()
        .putString("value", "${p.coin}|${p.long}|${p.entry}|${p.margin}|${p.leverage}").apply()

    fun clear() = prefs.edit().clear().apply()
}
