package com.arin.movie

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * Looks at a Perchance picture and rejects a distorted one — extra or missing legs, arms or fingers, twisted or fused
 * hands, a broken face (owner's request, 2026-12-07). A vision model on Hugging Face's router judges it, with the
 * owner's Hugging Face tokens in turn.
 */
object PictureCheck {
    enum class Verdict { Ok, Bad, Unknown }

    /** Who checked the last picture (for the log), and why it was rejected. */
    @Volatile var lastBy: String = ""
    @Volatile var lastWhy: String = ""

    private val MODELS = listOf("google/gemma-4-26B-A4B-it", "google/gemma-3-27b-it", "Qwen/Qwen3-VL-8B-Instruct")
    private const val URL = "https://router.huggingface.co/v1/chat/completions"

    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    /** Tokens that stopped working (out of free credit, refused) during this film. */
    private val spent = mutableSetOf<String>()

    fun reset() = spent.clear()

    private const val ASK =
        "You check AI-generated pictures for broken anatomy. Look carefully at every person in this picture: count the " +
            "arms, legs, hands and fingers, and look at the face. Answer BAD if anyone has an extra or missing arm, leg, " +
            "hand or foot, a third leg, more or fewer than five fingers on a visible hand, twisted, bent-backwards, fused " +
            "or melted hands or limbs, a distorted or doubled face, or bodies merged together. Otherwise answer OK. " +
            "Reply with OK or BAD first, then at most 8 words saying what is wrong."

    private fun small(jpg: ByteArray): String? = runCatching {
        val src = BitmapFactory.decodeByteArray(jpg, 0, jpg.size) ?: return null
        val scale = minOf(1f, 768f / maxOf(src.width, src.height))
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }.getOrNull()

    suspend fun check(jpg: ByteArray, tokens: List<String>): Verdict = withContext(Dispatchers.IO) {
        lastBy = ""; lastWhy = ""
        val b64 = small(jpg) ?: return@withContext Verdict.Unknown
        for (token in tokens.filter { it.isNotBlank() && it !in spent }) {
            for (model in MODELS) {
                val body = JSONObject()
                    .put("model", model)
                    .put("max_tokens", 40)
                    .put("temperature", 0)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
                        .put(JSONObject().put("type", "text").put("text", ASK))
                        .put(JSONObject().put("type", "image_url")
                            .put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))))))
                val req = Request.Builder().url(URL)
                    .header("Authorization", "Bearer $token")
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                val (code, text) = runCatching { http.newCall(req).execute().use { it.code to it.body?.string().orEmpty() } }
                    .getOrElse { -1 to "" }
                if (code == 401 || code == 402 || code == 403 || code == 429) { spent += token; break }   // next token
                if (code != 200) continue   // this model isn't served right now: the next one
                val answer = runCatching {
                    JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
                }.getOrDefault("").trim()
                val up = answer.uppercase()
                lastBy = "Hugging Face (${model.substringAfter('/')})"
                return@withContext when {
                    up.startsWith("BAD") || (up.contains("BAD") && !up.startsWith("OK")) -> {
                        lastWhy = answer.replaceFirst(Regex("(?i)^.*?\\bbad\\b"), "").trim(' ', ':', '-', '.', ',', '*').take(80)
                        Verdict.Bad
                    }
                    up.startsWith("OK") -> Verdict.Ok
                    else -> Verdict.Unknown
                }
            }
        }
        Verdict.Unknown
    }
}
