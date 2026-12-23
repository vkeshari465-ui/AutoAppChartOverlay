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
    data class Info(val timeframeMinutes: Int?, val leverage: Int?)

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val timeframe = Regex("^(1|2|3|5|10|15|30|45)m$|^(1|2|4|6|12)[hH]$|^1[dD]$")
    private val leverage = Regex("^(\\d{1,3})x$")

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
                    .map { it.text.trim() }
                // Several different values means a selector row, so the choice is unknown.
                val frames = words.filter { timeframe.matches(it) }.map(::minutes).distinct()
                val levers = words.mapNotNull { leverage.find(it)?.groupValues?.get(1)?.toInt() }.distinct()
                done.resume(Info(frames.singleOrNull(), levers.singleOrNull()))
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
