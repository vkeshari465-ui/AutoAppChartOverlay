package com.example.autoappchartoverlay.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.example.autoappchartoverlay.overlay.Signal
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Encrypted storage (AES256_SIV keys, AES256_GCM values). */
class SecureStore(context: Context) {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "secure_prefs",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var apiKey: String
        get() = prefs.getString("api_key", "").orEmpty()
        set(value) = prefs.edit().putString("api_key", value).apply()

    var model: String
        get() = prefs.getString("model", GeminiBiasClient.DEFAULT_MODEL).orEmpty()
        set(value) = prefs.edit().putString("model", value).apply()

    var chartArea: String
        get() = prefs.getString("chart_area", "").orEmpty()
        set(value) = prefs.edit().putString("chart_area", value).apply()

    var timeframe: Int
        get() = prefs.getInt("timeframe", 30)
        set(value) = prefs.edit().putInt("timeframe", value).apply()

    var symbol: String
        get() = prefs.getString("symbol", "BTC").orEmpty()
        set(value) = prefs.edit().putString("symbol", value).apply()

    var report: String
        get() = prefs.getString("report", "").orEmpty()
        set(value) = prefs.edit().putString("report", value).apply()

    var reportDay: String
        get() = prefs.getString("report_day", "").orEmpty()
        set(value) = prefs.edit().putString("report_day", value).apply()

    /** Notes the AI wrote from the app's own signal record. */
    var lessons: String
        get() = prefs.getString("lessons", "").orEmpty()
        set(value) = prefs.edit().putString("lessons", value).apply()

    var lessonsDay: String
        get() = prefs.getString("lessons_day", "").orEmpty()
        set(value) = prefs.edit().putString("lessons_day", value).apply()

    var targetPackage: String
        get() = prefs.getString("target", "").orEmpty()
        set(value) = prefs.edit().putString("target", value).apply()
}

class GeminiBiasClient(
    private val apiKey: () -> String,
    private val model: () -> String,
    private val lessons: () -> String = { "" }
) {
    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val COOLDOWN_MS = 20_000L
    }

    sealed class Result {
        data class Success(val signal: Signal, val confidence: Int, val reason: String) : Result()
        data class Failure(val message: String) : Result()
    }

    private var lastRequest = -COOLDOWN_MS

    fun cooldownRemainingMs(): Long =
        (lastRequest + COOLDOWN_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    suspend fun requestBias(frame: Bitmap, mask: Rect?): Result {
        val key = apiKey()
        if (key.isEmpty()) return Result.Failure("No API key")
        if (cooldownRemainingMs() > 0) return Result.Failure("Cooldown")
        lastRequest = SystemClock.elapsedRealtime()

        return withContext(Dispatchers.IO) {
            try {
                val body = buildBody(encode(frame, mask)).toByteArray()
                var backoff = 2000L
                var result: Result = Result.Failure("Rate limited")
                for (attempt in 0 until 4) {
                    val (code, text) = post(key, body)
                    if (code == 429) {
                        if (attempt < 3) delay(backoff)
                        backoff *= 2
                        continue
                    }
                    result = if (code == 200) parse(text) else Result.Failure("API error $code")
                    break
                }
                result
            } catch (e: IOException) {
                Result.Failure("Network timeout")
            } catch (e: org.json.JSONException) {
                Result.Failure("Bad AI reply")
            }
        }
    }

    private fun learned() = lessons().let {
        if (it.isEmpty()) "" else " Notes from this app's past results, treat as weak evidence: $it"
    }

    /** Turns the signal log into short notes. Returns null when it fails. */
    suspend fun learn(csv: String): String? {
        val key = apiKey()
        if (key.isEmpty()) return null
        val prompt = "This is a log of chart pattern markers. hit=1 means the next candle closed in " +
            "the marked direction. Write at most 8 short notes in simple Hinglish on when markers " +
            "worked or failed, with the counts behind each. Say clearly when the sample is too small. " +
            "Do not promise profit.\n$csv"
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", prompt)))))
            .toString().toByteArray()
        return withContext(Dispatchers.IO) {
            runCatching {
                val (code, text) = post(key, body, 60_000)
                if (code != 200) return@runCatching null
                val parts = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                (0 until parts.length()).joinToString("") { parts.getJSONObject(it).optString("text") }
                    .take(1500).ifBlank { null }
            }.getOrNull()
        }
    }

    /** News-grounded outlook using Google Search. Returns report text with sources. */
    suspend fun marketReport(symbol: String, pattern: String): String {
        val key = apiKey()
        if (key.isEmpty()) return "Pehle API key save karo."
        val now = java.util.Date().toString()
        val prompt = "Current time: $now. Search the web for the latest news and prices. " +
            "Reply in simple Hinglish, plain text, no markdown. Cover: 1) crypto market today, " +
            "2) US market, 3) Indian market, 4) news specific to $symbol, including hacks, delisting, " +
            "unlocks, 5) high-impact events in the next 24 hours. Then give a scenario for $symbol " +
            "for the next 15 minutes, 1 hour and 4 hours: bias (up, down or unclear), the reason, " +
            "and what would prove it wrong. Say unclear when evidence is weak. Never promise a move. " +
            "Pattern seen on the user's chart: ${pattern.ifEmpty { "none" }}." + learned()
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts",
                JSONArray().put(JSONObject().put("text", prompt)))))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            .toString().toByteArray()
        return withContext(Dispatchers.IO) {
            try {
                val (code, text) = post(key, body, 90_000)
                if (code != 200) {
                    val why = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                        .getOrDefault("")
                    return@withContext "API error $code. $why"
                }
                val candidate = JSONObject(text).getJSONArray("candidates").getJSONObject(0)
                val parts = candidate.getJSONObject("content").getJSONArray("parts")
                val out = StringBuilder()
                for (i in 0 until parts.length()) out.append(parts.getJSONObject(i).optString("text"))
                val chunks = candidate.optJSONObject("groundingMetadata")?.optJSONArray("groundingChunks")
                if (chunks == null || chunks.length() == 0) {
                    out.append("\n\nWARNING: is jawab me web sources nahi mile. Ispar bharosa mat karo.")
                } else {
                    out.append("\n\nSources:")
                    for (i in 0 until minOf(chunks.length(), 8)) {
                        val web = chunks.getJSONObject(i).optJSONObject("web") ?: continue
                        out.append("\n${web.optString("title")}: ${web.optString("uri")}")
                    }
                }
                out.append("\n\nYe andaza hai, guarantee nahi.").toString()
            } catch (e: IOException) {
                "Network problem. Dobara try karo."
            } catch (e: org.json.JSONException) {
                "AI ka jawab samajh nahi aaya."
            }
        }
    }

    private fun encode(frame: Bitmap, mask: Rect?): String {
        val copy = frame.copy(Bitmap.Config.ARGB_8888, true)
        if (mask != null) Canvas(copy).drawRect(mask, Paint().apply { color = Color.BLACK })
        // Drop the status bar area, where notifications can appear.
        val top = (copy.height * 0.06f).toInt()
        val cropped = Bitmap.createBitmap(copy, 0, top, copy.width, copy.height - top)
        val scale = (1280f / maxOf(cropped.width, cropped.height)).coerceAtMost(1f)
        val scaled = Bitmap.createScaledBitmap(
            cropped, (cropped.width * scale).toInt(), (cropped.height * scale).toInt(), true
        )
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun buildBody(image: String): String {
        val prompt = "Look at the price chart in this screenshot. Judge the short-term visual bias " +
            "of the most recent candles. Use NEUTRAL with low confidence if unclear or if there is " +
            "no chart. reason_short must be at most 6 words." + learned()
        val schema = JSONObject()
            .put("type", "OBJECT")
            .put(
                "properties", JSONObject()
                    .put("bias", JSONObject().put("type", "STRING")
                        .put("enum", JSONArray().put("UP").put("DOWN").put("NEUTRAL")))
                    .put("confidence", JSONObject().put("type", "INTEGER"))
                    .put("reason_short", JSONObject().put("type", "STRING"))
            )
            .put("required", JSONArray().put("bias").put("confidence").put("reason_short"))
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inline_data",
                JSONObject().put("mime_type", "image/jpeg").put("data", image)))
        return JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            .put("generationConfig", JSONObject()
                .put("responseMimeType", "application/json")
                .put("responseSchema", schema))
            .toString()
    }

    private fun post(key: String, body: ByteArray, readMs: Int = 20_000): Pair<Int, String> {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${model()}:generateContent")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = readMs
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("x-goog-api-key", key)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code == 200) connection.inputStream else connection.errorStream
            return code to (stream?.bufferedReader()?.use { it.readText() } ?: "")
        } finally {
            connection.disconnect()
        }
    }

    private fun parse(response: String): Result {
        val parts = JSONObject(response).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts")
        val text = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            if (!part.optBoolean("thought")) text.append(part.optString("text"))
        }
        val json = JSONObject(text.toString())
        val signal = when (json.getString("bias")) {
            "UP" -> Signal.UP
            "DOWN" -> Signal.DOWN
            else -> Signal.NEUTRAL
        }
        val reason = json.optString("reason_short").split(" ").take(6).joinToString(" ")
        return Result.Success(signal, json.optInt("confidence").coerceIn(0, 100), reason)
    }
}
