package com.example.autoappchartoverlay.analysis

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** On-device OCR for the chart's timeframe and leverage labels. Nothing leaves the phone. */
class ScreenReader {
    /** [axisTop] is the top of the chart's time labels, i.e. the bottom edge of the candles. */
    data class Info(val timeframeMinutes: Int?, val leverage: Int?, val axisTop: Int? = null, val amount: Double? = null)

    private val clock = Regex("^\\d{1,2}:\\d{2}$")

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val timeframe = Regex("^(1|2|3|5|10|15|30|45)m$|^(1|2|4|6|12)[hH]$|^1[dD]$")
    private val typed = Regex("^\\d[\\d,]*(\\.\\d+)?$")
    private val leverage = Regex("^(\\d{1,3})\\s?[xX×]$")

    suspend fun read(frame: Bitmap, mask: Rect?): Info = suspendCancellableCoroutine { done ->
        recognizer.process(InputImage.fromBitmap(frame, 0))
            .addOnSuccessListener { text ->
                val words = text.textBlocks.flatMap { it.lines }.flatMap { it.elements }
                    // Skip the status bar and our own pill.
                    .filter { word ->
                        val box = word.boundingBox
                        box != null && box.top > frame.height * 0.06f &&
                            (mask == null || !Rect.intersects(mask, box))
                    }
                val strings = words.map { it.text.trim() }
                // Three or more clock labels in one row are the time axis.
                val times = words.filter { clock.matches(it.text.trim()) }.mapNotNull { it.boundingBox }
                val axisTop = times
                    .map { a -> times.filter { kotlin.math.abs(it.top - a.top) < a.height() } }
                    .filter { it.size >= 3 }
                    .maxByOrNull { it.size }
                    ?.minOf { it.top }
                // Selected leverage is the value written just before the word "Leverage".
                val selected = words.filter { it.text.startsWith("Leverage", true) }.firstNotNullOfOrNull { tag ->
                    val t = tag.boundingBox!!
                    words.filter { w ->
                        val b = w.boundingBox!!
                        leverage.matches(w.text.trim()) && b.right <= t.left + t.height() &&
                            kotlin.math.abs(b.centerY() - t.centerY()) < t.height()
                    }.maxByOrNull { it.boundingBox!!.right }?.text?.let { leverage.find(it.trim())?.groupValues?.get(1)?.toInt() }
                }
                // The typed rupee amount sits just under its "Amount" label, left aligned.
                val amount = words.filter { it.text.startsWith("Amount", true) }.firstNotNullOfOrNull { tag ->
                    val t = tag.boundingBox!!
                    words.filter { w ->
                        val b = w.boundingBox!!
                        typed.matches(w.text.trim()) && b.top > t.top + t.height() / 2 &&
                            b.top < t.bottom + t.height() * 3 && kotlin.math.abs(b.left - t.left) < t.height() * 2
                    }.minByOrNull { it.boundingBox!!.top }?.text?.trim()?.replace(",", "")?.toDoubleOrNull()
                }
                // Several different values means a selector row, so the choice is unknown.
                val frames = strings.filter { timeframe.matches(it) }.map(::minutes).distinct()
                done.resume(Info(frames.singleOrNull(), selected, axisTop, amount))
            }
            .addOnFailureListener { done.resume(Info(null, null)) }
    }

    private fun minutes(label: String): Int {
        val number = label.dropLast(1).toInt()
        return when (label.last().lowercaseChar()) {
            'h' -> number * 60
            'd' -> number * 1440
            else -> number
        }
    }

    fun close() = recognizer.close()
}
