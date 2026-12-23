package com.example.autoappchartoverlay.position

/** Trailing exit: the level only ever moves in the trade's favour. */
class ExitPlan(private val position: Position) {
    private val side = if (position.long) 1.0 else -1.0
    private val size = position.margin * position.leverage
    private var best = position.entry
    private var level: Double? = null

    data class State(val profit: Double, val exit: Double, val hit: Boolean, val locked: Double, val liquidation: Double)

    private fun profitAt(price: Double) =
        size * side * (price - position.entry) / position.entry - size * FEES

    /** [swing] is the usual one-minute price range. */
    fun update(price: Double, swing: Double): State {
        if ((price - best) * side > 0) best = price
        // Room for normal noise, but never risk more than a fifth of the margin from the peak.
        val room = minOf(maxOf(swing * 2, price * 0.002), best * 0.2 / position.leverage)
        var next = best - side * room
        // Once comfortably ahead, do not let the trade turn into a loss.
        val breakeven = position.entry * (1 + side * FEES)
        if ((best - breakeven) * side > room) {
            next = if (side > 0) maxOf(next, breakeven) else minOf(next, breakeven)
        }
        val old = level
        val exit = when {
            old == null -> next
            side > 0 -> maxOf(old, next)
            else -> minOf(old, next)
        }
        level = exit
        return State(
            profitAt(price), exit, (price - exit) * side <= 0, profitAt(exit),
            position.entry * (1 - side / position.leverage)
        )
    }

    companion object {
        /** Assumed round-trip fees; the exchange's real charge may differ. */
        const val FEES = 0.0012
    }
}
