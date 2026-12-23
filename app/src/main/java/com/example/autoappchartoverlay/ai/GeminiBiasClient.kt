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

    var targetPackage: String
        get() = prefs.getString("target", "").orEmpty()
        set(value) = prefs.edit().putString("target", value).apply()
}

class GeminiBiasClient(
    private val apiKey: () -> String,
    private val model: () -> String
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
            "no chart. reason_short must be at most 6 words."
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

    private fun post(key: String, body: ByteArray): Pair<Int, String> {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${model()}:generateContent")
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 20_000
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
