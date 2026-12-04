package com.meera.app

import org.json.JSONArray
import org.json.JSONObject

/** Talks to the AI the user picked in Settings (Gemini, OpenAI, Claude, OpenRouter, Groq or any Custom API). */
object Llm {
    data class Msg(val role: String, val text: String) // role: user | assistant

    class Config(val format: String, val baseUrl: String, val key: String, val model: String)

    private val DEFAULT_MODELS = mapOf(
        "gemini" to "gemini-flash-latest", "openai" to "gpt-4.1-mini", "anthropic" to "claude-haiku-4-5",
        "openrouter" to "openrouter/auto", "groq" to "llama-3.3-70b-versatile"
    )
    private val BASES = mapOf(
        "gemini" to "https://generativelanguage.googleapis.com/v1beta", "openai" to "https://api.openai.com/v1",
        "anthropic" to "https://api.anthropic.com", "openrouter" to "https://openrouter.ai/api/v1",
        "groq" to "https://api.groq.com/openai/v1"
    )

    fun config(): Config? {
        val b = Prefs.obj("brain")
        val provider = b.optString("provider", "gemini").ifBlank { "gemini" }
        if (provider == "custom") {
            val c = b.optJSONObject("custom") ?: return null
            val base = c.optString("baseUrl").trim().trimEnd('/')
            if (base.isBlank()) return null
            return Config(c.optString("format", "openai"), base, c.optString("key").trim(), c.optString("model").trim())
        }
        val key = b.optJSONObject("keys")?.optString(provider).orEmpty().trim()
        if (key.isBlank()) return null
        val model = b.optJSONObject("models")?.optString(provider).orEmpty().trim().ifBlank { DEFAULT_MODELS[provider] ?: "" }
        val format = when (provider) { "gemini" -> "gemini"; "anthropic" -> "anthropic"; else -> "openai" }
        return Config(format, BASES[provider] ?: "", key, model)
    }

    /** Returns the model's text reply. Throws with a readable message on failure. */
    fun chat(system: String, history: List<Msg>, imageB64: String? = null, imageMime: String = "image/jpeg", json: Boolean = true): String {
        val cfg = config() ?: throw IllegalStateException("No AI key yet. Open Settings ⚙ → Brain and add a key (Gemini has a free one).")
        return when (cfg.format) {
            "gemini" -> gemini(cfg, system, history, imageB64, imageMime, json)
            "anthropic" -> anthropic(cfg, system, history, imageB64, imageMime)
            else -> openai(cfg, system, history, imageB64, imageMime)
        }
    }

    private fun gemini(cfg: Config, system: String, history: List<Msg>, img: String?, mime: String, json: Boolean): String {
        val contents = JSONArray()
        history.forEachIndexed { i, m ->
            val parts = JSONArray().put(JSONObject().put("text", m.text))
            if (img != null && i == history.lastIndex) parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", mime).put("data", img)))
            contents.put(JSONObject().put("role", if (m.role == "assistant") "model" else "user").put("parts", parts))
        }
        val gen = JSONObject().put("temperature", 0.9)
        if (json) gen.put("responseMimeType", "application/json")
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", contents).put("generationConfig", gen)
        val url = "${cfg.baseUrl}/models/${cfg.model}:generateContent"
        val r = Http.request(url, body = body.toString(), headers = mapOf("x-goog-api-key" to cfg.key))
        if (!r.ok) throw RuntimeException(errorText(r))
        val parts = JSONObject(r.text).optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw RuntimeException("Empty reply from Gemini")
        val sb = StringBuilder()
        for (i in 0 until parts.length()) { val p = parts.getJSONObject(i); if (!p.optBoolean("thought")) sb.append(p.optString("text")) }
        return sb.toString()
    }

    private fun openai(cfg: Config, system: String, history: List<Msg>, img: String?, mime: String): String {
        val msgs = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        history.forEachIndexed { i, m ->
            if (img != null && i == history.lastIndex) {
                val content = JSONArray()
                    .put(JSONObject().put("type", "text").put("text", m.text))
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:$mime;base64,$img")))
                msgs.put(JSONObject().put("role", "user").put("content", content))
            } else msgs.put(JSONObject().put("role", m.role).put("content", m.text))
        }
        val body = JSONObject().put("model", cfg.model).put("messages", msgs).put("temperature", 0.9)
        val headers = mutableMapOf<String, String>()
        if (cfg.key.isNotBlank()) headers["Authorization"] = "Bearer ${cfg.key}"
        headers["HTTP-Referer"] = "https://github.com/sanjoyingti/Claude"; headers["X-Title"] = "Meera"
        val r = Http.request("${cfg.baseUrl}/chat/completions", body = body.toString(), headers = headers)
        if (!r.ok) throw RuntimeException(errorText(r))
        val msg = JSONObject(r.text).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: throw RuntimeException("Empty reply")
        return msg.optString("content")
    }

    private fun anthropic(cfg: Config, system: String, history: List<Msg>, img: String?, mime: String): String {
        val msgs = JSONArray()
        history.forEachIndexed { i, m ->
            val content = JSONArray()
            if (img != null && i == history.lastIndex) content.put(JSONObject().put("type", "image")
                .put("source", JSONObject().put("type", "base64").put("media_type", mime).put("data", img)))
            content.put(JSONObject().put("type", "text").put("text", m.text))
            msgs.put(JSONObject().put("role", m.role).put("content", content))
        }
        val body = JSONObject().put("model", cfg.model).put("max_tokens", 1024).put("system", system).put("messages", msgs)
        val base = if (cfg.baseUrl.endsWith("/v1")) cfg.baseUrl else "${cfg.baseUrl}/v1"
        val r = Http.request("$base/messages", body = body.toString(),
            headers = mapOf("x-api-key" to cfg.key, "anthropic-version" to "2023-06-01"))
        if (!r.ok) throw RuntimeException(errorText(r))
        val arr = JSONObject(r.text).optJSONArray("content") ?: throw RuntimeException("Empty reply")
        val sb = StringBuilder()
        for (i in 0 until arr.length()) { val p = arr.getJSONObject(i); if (p.optString("type") == "text") sb.append(p.optString("text")) }
        return sb.toString()
    }

    /** Pulls the first JSON object out of a reply (models sometimes wrap it in ``` fences or text). */
    fun extractJson(text: String): JSONObject? {
        val t = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        try { return JSONObject(t) } catch (_: Exception) {}
        val s = text.indexOf('{'); val e = text.lastIndexOf('}')
        if (s >= 0 && e > s) try { return JSONObject(text.substring(s, e + 1)) } catch (_: Exception) {}
        return null
    }
}
