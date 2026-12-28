package com.arin.llm

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Talks to every provider. Free models, Gemini and ChatGPT share the OpenAI chat format;
 * Claude uses the Anthropic Messages format.
 */
object Llm {
    private const val FREE_BASE = "https://text.pollinations.ai"
    // A second keyless, OpenAI-compatible free source (no account, no key). Its models are tagged with this prefix.
    private const val LLM7_BASE = "https://api.llm7.io/v1"
    private const val LLM7_PREFIX = "llm7:"
    private const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta/openai"
    private const val OPENAI_BASE = "https://api.openai.com/v1"
    private const val ANTHROPIC_BASE = "https://api.anthropic.com/v1"
    private const val ANTHROPIC_VERSION = "2023-06-01"

    /**
     * Streams a reply. [maxTokens] asks for a longer answer (Build mode writes whole apps); null leaves the
     * service's default, which for some (DeepSeek-style APIs) is only about 4,000 tokens.
     */
    /**
     * "Think less" (Settings): ask for low reasoning effort (and, for DeepSeek, thinking off), since thinking is
     * billed as output. If a service rejects those fields, the request is sent again without them.
     */
    @Volatile var thinkLess: Boolean = false

    /**
     * [boss] = the main model in worker mode (ARIN-PROTECTED: boss-minimum-credit): it only directs, so it goes straight
     * to its API (never through the Claude Code harness, whose own instructions cost thousands of tokens per message)
     * and thinks as little as the service allows (DeepSeek's billed thinking switched off).
     */
    fun stream(provider: Provider, key: String, model: String, system: String, turns: List<Turn>, maxTokens: Int? = null, cache: Boolean = false, endpoint: CustomApi.Endpoint? = null, conv: String = "", boss: Boolean = false,
               /** A big problem or puzzle: the main model thinks fully, even in worker mode (smart thinking). */
               hard: Boolean = false,
               /** A plain question (not a task): answered directly, with the model's reasoning switched off where the service allows. */
               quick: Boolean = false): Flow<Delta> {
        // ARIN-PROTECTED: tab-isolation — each chat gets its own Claude Code session; one chat never reuses another's.
        val purpose = if (conv.isBlank()) "chat:oneoff-" + System.nanoTime() else "chat:$conv" // no conv id: a one-off session, never a shared one
        val customInstr = runCatching { com.arin.data.Settings(com.arin.ArinApp.instance).secret("CUSTOM_INSTRUCTIONS") }.getOrDefault("")
        val effectiveSystem = if (customInstr.isNotBlank() && !boss) system + "\n\nCUSTOM INSTRUCTIONS (from the owner):\n" + customInstr else system
        if (provider.keyMissing(key)) {
            throw LlmException("Add your ${provider.label} API key in Settings, or switch to Free models.")
        }
        if (model.isBlank()) throw LlmException("Pick a model first, or type a model id in Settings → Custom API.")
        return when (provider) {
            Provider.Free -> ThinkFilter.wrap(model, freeStream(model, effectiveSystem, turns, maxTokens))
            Provider.Gemini -> withOpenClaudeFallback(GEMINI_BASE, key, model, effectiveSystem, turns, purpose, conv, boss, quick) {
                lessThinking(boss && !hard || quick) { low -> openAiStream("$GEMINI_BASE/chat/completions", bearer(key), model, effectiveSystem, turns, maxTokens = maxTokens, lowReasoning = low) }
            }
            // OpenAI's newer models take max_completion_tokens; leave ChatGPT on its default.
            Provider.ChatGPT -> withOpenClaudeFallback(OPENAI_BASE, key, model, effectiveSystem, turns, purpose, conv, boss, quick) {
                openAiStream("$OPENAI_BASE/chat/completions", bearer(key), model, effectiveSystem, turns)
            }
            Provider.Claude -> withOpenClaudeFallback(ANTHROPIC_BASE, key, model, effectiveSystem, turns, purpose, conv, boss, quick, anthropic = true) {
                anthropicStream("$ANTHROPIC_BASE/messages", anthropicHeaders(key), key, model, effectiveSystem, turns, maxTokens, cache)
            }
            // ARIN-PROTECTED: claude-harness — one running Claude Code session per conversation (cached, low usage).
            Provider.ClaudeCode -> com.arin.claudecode.Harness.stream(model, effectiveSystem, turns, purpose = purpose)
            Provider.Custom -> (endpoint ?: CustomApi.current()).let { ep ->
                if (isVideoModel(model)) return videoGenStream(ep.baseUrl, key, model, turns)
                val direct0 = when (ep.format) {
                    ApiFormat.OpenAI -> lessThinking(boss && !hard || quick) { low -> withUsage(ep.chatUrl()) { u -> openAiStream(ep.chatUrl(), bearer(key), model, effectiveSystem, turns, maxTokens = maxTokens, lowReasoning = low, usage = u) } }
                    ApiFormat.Anthropic -> anthropicStream(ep.chatUrl(), customAnthropicHeaders(key), key, model, effectiveSystem, turns, maxTokens, cache)
                }
                // ARIN-PROTECTED: credit-saver — stay under a free pool's requests-per-minute limit (waits, never fails).
                val direct = kotlinx.coroutines.flow.flow {
                    com.arin.selffix.CreditSaver.throttle(ep.baseUrl)
                    // Reasoning written into the reply (often only its closing </think>) goes to the reasoning, not the answer.
                    ThinkFilter.wrap(model, direct0).collect { emit(it) }
                }
                // ARIN-PROTECTED: claude-harness for Custom APIs — the same API, key and model (never changed), run
                // through the Claude Code harness for its tools and caching. If the harness can't start, the API is
                // used directly exactly as before.
                val app = com.arin.ArinApp.instance
                // Build mode: the model gets every tool and works in its own project folder (Arin collects the files).
                val building = conv.contains("|build:") || conv.startsWith("build:")
                // The phone's own offline model is always used directly (the harness would only slow it down).
                if (boss || conv in directConvs || !com.arin.claudecode.Harness.customOn(app) || !com.arin.terminal.Linux.installed(app) || LocalModel.isLocal(ep.baseUrl)) direct
                else kotlinx.coroutines.flow.flow {
                    var started = false
                    try {
                        com.arin.claudecode.Harness.stream(model, effectiveSystem, turns, purpose = purpose,
                            custom = com.arin.claudecode.Harness.Custom(ep.baseUrl, key, ep.format == ApiFormat.Anthropic),
                            tools = if (building) com.arin.claudecode.Harness.BUILD_TOOLS else com.arin.claudecode.Harness.TOOLS)
                            .collect { started = true; emit(it) }
                    } catch (e: Exception) {
                        if (started || e is kotlinx.coroutines.CancellationException) throw e
                        direct.collect { emit(it) }
                    }
                }
            }
        }
    }


    private fun withOpenClaudeFallback(
        baseUrl: String,
        key: String,
        model: String,
        system: String,
        turns: List<Turn>,
        purpose: String,
        conv: String,
        boss: Boolean,
        quick: Boolean,
        anthropic: Boolean = false,
        direct: () -> Flow<Delta>,
    ): Flow<Delta> {
        val app = com.arin.ArinApp.instance
        val building = conv.contains("|build:") || conv.startsWith("build:")
        if (boss || quick || conv in directConvs || !com.arin.claudecode.Harness.customOn(app) ||
            !com.arin.terminal.Linux.installed(app) || !com.arin.claudecode.OpenClaude.installedSync(app)
        ) return direct()
        return kotlinx.coroutines.flow.flow {
            var started = false
            try {
                com.arin.claudecode.Harness.stream(
                    model, system, turns, purpose = purpose,
                    custom = com.arin.claudecode.Harness.Custom(baseUrl, key, anthropic = anthropic),
                    tools = if (building) com.arin.claudecode.Harness.BUILD_TOOLS else com.arin.claudecode.Harness.TOOLS,
                ).collect { started = true; emit(it) }
            } catch (e: Exception) {
                if (started || e is kotlinx.coroutines.CancellationException) throw e
                direct().collect { emit(it) }
            }
        }
    }

    /** Conversations (a build whose harness failed) that now go straight to their API, without the Claude harness. */
    val directConvs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Hosts that refused "stream_options" (usage reports): asked without it from then on. */
    private val noUsage = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Asks the service to report usage (cached tokens) at the end; if it refuses that before answering, asks without. */
    private fun withUsage(url: String, make: (Boolean) -> Flow<Delta>): Flow<Delta> {
        val h = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault(url)
        val wanted = (h.contains("deepseek") || h.contains("experientiallabs") || h.contains("openrouter")) && h !in noUsage
        if (!wanted) return make(false)
        return kotlinx.coroutines.flow.flow {
            var emitted = false
            try {
                make(true).collect { emitted = true; emit(it) }
            } catch (e: LlmException) {
                val m = e.message.orEmpty().lowercase()
                if (emitted || !(m.contains("stream_options") || m.contains("include_usage") || m.contains("400") || m.contains("unknown") || m.contains("unrecognized"))) throw e
                noUsage += h
                make(false).collect { emit(it) }
            }
        }
    }

    /** Run with "think less" fields when it's on; if the service refuses them before answering, run without. */
    private fun lessThinking(force: Boolean = false, make: (Boolean) -> Flow<Delta>): Flow<Delta> {
        if (!thinkLess && !force) return make(false)
        return kotlinx.coroutines.flow.flow {
            var started = false
            try {
                make(true).collect { started = true; emit(it) }
            } catch (e: LlmException) {
                val m = e.message.orEmpty().lowercase()
                val refused = listOf("reasoning", "thinking", "unrecognized", "unknown", "not supported", "unsupported", "invalid param", "extra")
                    .any { it in m }
                if (started || !refused) throw e
                make(false).collect { emit(it) }
            }
        }
    }

    private data class FreeTarget(val url: String, val headers: Map<String, String>, val model: String, val extra: Boolean)

    /** The free sources to try, the picked model first, then keyless fallbacks across both providers. */
    private fun freeTargets(model: String): List<FreeTarget> {
        fun pol(m: String) = FreeTarget("$FREE_BASE/openai", emptyMap(), m, true)
        fun llm7(m: String) = FreeTarget("$LLM7_BASE/chat/completions", bearer("unused"), m, false)
        val chosen = if (model.startsWith(LLM7_PREFIX)) llm7(model.removePrefix(LLM7_PREFIX)) else pol(model)
        // The person's own free keys (Free tokens tab) — bigger and faster, so they come before the keyless fallbacks.
        val pooled = CustomApi.freePool.map { FreeTarget("${it.baseUrl}/chat/completions", bearer(it.key), it.model.ifBlank { "auto" }, false) }
        val keyless = listOf(pol("openai"), llm7("gpt-4o-mini"), pol("mistral"), llm7("deepseek-r1"))
        return (listOf(chosen) + pooled + keyless).distinctBy { it.url + "|" + it.model }
    }

    /** How long a free model may take to send its first word before Arin gives up and tries a faster free model. */
    private const val FREE_FIRST_TOKEN_MS = 9_000L

    /**
     * Free models with automatic fallover: if the chosen keyless model errors, is rate-limited, OR is just slow to
     * start (a queued free proxy), Arin quietly switches to the next free model — so a reply still comes quickly.
     */
    private fun freeStream(model: String, system: String, turns: List<Turn>, maxTokens: Int?): Flow<Delta> =
        kotlinx.coroutines.flow.channelFlow {
            val targets = freeTargets(model)
            var last: Throwable? = null
            for ((i, t) in targets.withIndex()) {
                val inner = kotlinx.coroutines.channels.Channel<Delta>(kotlinx.coroutines.channels.Channel.BUFFERED)
                val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                    try {
                        openAiStream(t.url, t.headers, t.model, system, turns, extra = t.extra, maxTokens = maxTokens).collect { inner.send(it) }
                        inner.close()
                    } catch (e: Throwable) {
                        inner.close(e)
                    }
                }
                // Wait for the FIRST word, with a deadline. No deadline once words are flowing.
                val first = kotlinx.coroutines.withTimeoutOrNull(FREE_FIRST_TOKEN_MS) { inner.receiveCatching() }
                if (first == null) {
                    job.cancel(); last = LlmException("A free model was slow to start; Arin switched to a faster one."); continue
                }
                if (first.isClosed) {
                    last = first.exceptionOrNull() ?: last
                    job.cancel()
                    if (i == targets.lastIndex) throw (last ?: LlmException("No free model answered."))
                    continue
                }
                // First word arrived: commit to this free model and forward the whole reply.
                send(first.getOrThrow())
                for (d in inner) send(d)
                job.join()
                return@channelFlow
            }
            throw (last ?: LlmException("No free model answered."))
        }

    /** The provider's current models, newest-looking first; falls back to the built-in list. */
    suspend fun models(provider: Provider, key: String): List<ModelOption> {
        val fallback = DefaultModels.of(provider)
        if (provider.keyMissing(key)) return fallback
        val found = runCatching {
            when (provider) {
                Provider.Free -> (runCatching { freeModels() }.getOrDefault(emptyList()) + runCatching { llm7Models() }.getOrDefault(emptyList()))
                    .ifEmpty { fallback }
                Provider.Claude -> listIds("$ANTHROPIC_BASE/models", anthropicHeaders(key), "data", "id", "display_name")
                Provider.Gemini -> listIds("$GEMINI_BASE/models", bearer(key), "data", "id", null)
                    .filter { it.id.contains("gemini") }
                    .map { ModelOption(it.id.removePrefix("models/"), it.label.removePrefix("models/")) }
                Provider.ChatGPT -> listIds("$OPENAI_BASE/models", bearer(key), "data", "id", null)
                    .filter { m -> m.id.startsWith("gpt-") && listOf("audio", "realtime", "image", "tts", "transcribe", "search").none { it in m.id } }
                    .sortedByDescending { it.id }
                Provider.Custom -> customModels(key)
                Provider.ClaudeCode -> com.arin.claudecode.ClaudeAccounts.models(com.arin.ArinApp.instance) // each account's models
            }
        }.getOrNull().orEmpty()
        if (provider == Provider.Custom) {
            // Keep the typed model id at the top even when the service lists others.
            val manual = CustomApi.manualModel
            // Models this service is known for but doesn't always list (e.g. ones that need access turned on).
            val known = CustomApi.presetFor()?.models.orEmpty()
                .filter { (_, id) -> found.none { it.id == id } }
                .map { (label, id) -> ModelOption(id, label) }
            val typed = if (manual.isNotBlank() && found.none { it.id == manual } && known.none { it.id == manual }) {
                listOf(ModelOption(manual, manual))
            } else emptyList()
            if (typed.isNotEmpty() || known.isNotEmpty()) return typed + known + found
        }
        return found.ifEmpty { fallback }
    }

    /** No key (a base-URL-only Custom API): no Authorization header at all. */
    private fun bearer(key: String) = if (key.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer $key")

    private fun anthropicHeaders(key: String) = (if (key.isBlank()) emptyMap() else mapOf("x-api-key" to key)) + mapOf("anthropic-version" to ANTHROPIC_VERSION)

    /** Claude-compatible gateways accept either header; send both. */
    private fun customAnthropicHeaders(key: String) = anthropicHeaders(key) + bearer(key)

    /** Ids that are clearly not chat models. */
    private val notChat = listOf(
        "embed", "whisper", "tts", "transcribe", "moderation", "rerank", "dall-e", "gpt-image",
        "imagen", "flux", "stable-diffusion", "sdxl", "guard",
    )

    private suspend fun customModels(key: String): List<ModelOption> {
        val headers = if (CustomApi.format == ApiFormat.Anthropic) customAnthropicHeaders(key) else bearer(key)
        return listIds(CustomApi.modelsUrl(), headers, "data", "id", if (CustomApi.format == ApiFormat.Anthropic) "display_name" else "name")
            .filter { m -> notChat.none { m.id.lowercase().contains(it) } }
    }

    /**
     * Every model a service at [baseUrl] offers, read from its own model list — with [key] when given, or with no key at
     * all (a base-URL-only service). Accepts {"data":[…]}, {"models":[…]} or a plain array, of ids or objects.
     */
    suspend fun modelsAt(baseUrl: String, format: ApiFormat, key: String): List<ModelOption> {
        val base = baseUrl.trimEnd('/')
        val url = if (format == ApiFormat.Anthropic) (if (base.endsWith("/v1")) "$base/models" else "$base/v1/models") else "$base/models"
        val headers = if (format == ApiFormat.Anthropic) customAnthropicHeaders(key) else bearer(key)
        val root = Http.getJson(url, headers)
        val items = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["data"] as? JsonArray) ?: (root["models"] as? JsonArray) ?: return emptyList()
            else -> return emptyList()
        }
        return items.mapNotNull { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull?.let { ModelOption(it, it) }
                is JsonObject -> {
                    val id = listOf("id", "name", "model").firstNotNullOfOrNull { (el[it] as? JsonPrimitive)?.contentOrNull } ?: return@mapNotNull null
                    val label = listOf("display_name", "title", "name").firstNotNullOfOrNull { (el[it] as? JsonPrimitive)?.contentOrNull } ?: id
                    ModelOption(id, label)
                }
                else -> null
            }
        }.distinctBy { it.id }
    }

    private suspend fun listIds(url: String, headers: Map<String, String>, arrayKey: String, idKey: String, labelKey: String?): List<ModelOption> {
        val root = Http.getJson(url, headers) as? JsonObject ?: return emptyList()
        val items = root[arrayKey] as? JsonArray ?: return emptyList()
        return items.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val id = (o[idKey] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val label = labelKey?.let { (o[it] as? JsonPrimitive)?.contentOrNull } ?: id
            ModelOption(id, label)
        }
    }

    private suspend fun freeModels(): List<ModelOption> {
        val list = Http.getJson("$FREE_BASE/models") as? JsonArray ?: return emptyList()
        return list.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            // Only models open to everyone with no key.
            val tier = (o["tier"] as? JsonPrimitive)?.contentOrNull
            if (tier != null && tier != "anonymous") return@mapNotNull null
            val output = (o["output_modalities"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (output != null && "text" !in output) return@mapNotNull null
            // Dormant: allow uncensored models in the free model list
            val desc = (o["description"] as? JsonPrimitive)?.contentOrNull?.substringBefore(" (")
            ModelOption(name, "${desc ?: name} (free)")
        }
    }

    /** Keyless free models from LLM7 (no account). Text chat models only. */
    private suspend fun llm7Models(): List<ModelOption> {
        val root = Http.getJson("$LLM7_BASE/models")
        val arr = (root as? JsonObject)?.get("data") as? JsonArray ?: root as? JsonArray ?: return emptyList()
        val skip = listOf("flux", "sd", "dall", "whisper", "tts", "image", "embed", "audio", "vision")
        return arr.mapNotNull { el ->
            val id = ((el as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            if (skip.any { id.contains(it, true) }) return@mapNotNull null
            ModelOption("$LLM7_PREFIX$id", "$id (free · LLM7)")
        }.take(14)
    }

    private fun openAiStream(
        url: String,
        headers: Map<String, String>,
        model: String,
        system: String,
        turns: List<Turn>,
        extra: Boolean = false,
        maxTokens: Int? = null,
        lowReasoning: Boolean = false,
        usage: Boolean = false,
    ): Flow<Delta> {
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            if (usage) putJsonObject("stream_options") { put("include_usage", true) }
            if (maxTokens != null) put("max_tokens", maxTokens)
            if (lowReasoning) {
                put("reasoning_effort", "low")
                // DeepSeek: thinking on by default and billed as output; switch it off.
                if (model.contains("deepseek", ignoreCase = true)) { putJsonObject("thinking") { put("type", "disabled") }; put("enable_thinking", false) }
            }
            if (extra) {
                put("private", true) // keep prompts out of the free service's public feed
                put("referrer", "arin-android")
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", system)
                }
                turns.forEach { t ->
                    addJsonObject {
                        put("role", if (t.fromUser) "user" else "assistant")
                        if (!t.hasMedia) {
                            put("content", t.text)
                        } else {
                            // OpenAI-style parts: text, images as data URLs, PDFs as files.
                            putJsonArray("content") {
                                addJsonObject { put("type", "text"); put("text", t.text) }
                                t.images.forEach { img ->
                                    addJsonObject {
                                        put("type", "image_url")
                                        putJsonObject("image_url") { put("url", "data:${img.mime};base64,${img.base64}") }
                                    }
                                }
                                t.pdfs.forEach { pdf ->
                                    addJsonObject {
                                        put("type", "file")
                                        putJsonObject("file") {
                                            put("filename", pdf.name)
                                            put("file_data", "data:application/pdf;base64,${pdf.base64}")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }.toString()
        return Http.sse(url, headers, body).mapNotNull { data ->
            val o = Http.parseObject(data) ?: return@mapNotNull null
            (o["error"] as? JsonObject)?.let { err ->
                throw LlmException((err["message"] as? JsonPrimitive)?.contentOrNull ?: "The model returned an error.")
            }
            // Usage (sent with the last chunk): how many input tokens the server's cache served, for the credit saver.
            (o["usage"] as? JsonObject)?.let { u ->
                fun n(x: kotlinx.serialization.json.JsonElement?) = (x as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
                val cached = n(u["prompt_cache_hit_tokens"]).takeIf { it > 0 } ?: n((u["prompt_tokens_details"] as? JsonObject)?.get("cached_tokens"))
                runCatching { com.arin.selffix.CreditSaver.recordUsage(url, n(u["prompt_tokens"]), cached, n(u["completion_tokens"])) }
            }
            val choice = (o["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return@mapNotNull null
            val delta = choice["delta"] as? JsonObject ?: return@mapNotNull null
            val text = (delta["content"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val thinking = ((delta["reasoning_content"] ?: delta["reasoning"]) as? JsonPrimitive)?.contentOrNull.orEmpty()
            when {
                text.isNotEmpty() -> Delta.Text(text)
                thinking.isNotEmpty() -> Delta.Thinking(thinking)
                else -> null
            }
        }
    }

    private fun anthropicStream(url: String, headers: Map<String, String>, key: String, model: String, system: String, turns: List<Turn>, maxTokens: Int? = null, cache: Boolean = false): Flow<Delta> {
        val body = buildJsonObject {
            put("model", model)
            put("max_tokens", maxTokens ?: 8192)
            put("stream", true)
            // Prompt caching: cache the big stable prefix (system + conversation) so each turn re-reads it
            // at a fraction of the cost. Full context is still sent — nothing is dropped.
            if (cache) {
                putJsonArray("system") {
                    addJsonObject {
                        put("type", "text"); put("text", system)
                        putJsonObject("cache_control") { put("type", "ephemeral") }
                    }
                }
            } else put("system", system)
            val lastIdx = turns.lastIndex
            putJsonArray("messages") {
                turns.forEachIndexed { idx, t ->
                    val markCache = cache && idx == lastIdx   // breakpoint at the end of the prefix
                    addJsonObject {
                        put("role", if (t.fromUser) "user" else "assistant")
                        if (!t.hasMedia && !markCache) {
                            put("content", t.text)
                        } else {
                            // Anthropic content blocks: documents and images first, then the question.
                            putJsonArray("content") {
                                t.pdfs.forEach { pdf ->
                                    addJsonObject {
                                        put("type", "document")
                                        putJsonObject("source") {
                                            put("type", "base64")
                                            put("media_type", "application/pdf")
                                            put("data", pdf.base64)
                                        }
                                        put("title", pdf.name)
                                    }
                                }
                                t.images.forEach { img ->
                                    addJsonObject {
                                        put("type", "image")
                                        putJsonObject("source") {
                                            put("type", "base64")
                                            put("media_type", img.mime)
                                            put("data", img.base64)
                                        }
                                    }
                                }
                                addJsonObject {
                                    put("type", "text"); put("text", t.text)
                                    if (markCache) putJsonObject("cache_control") { put("type", "ephemeral") }
                                }
                            }
                        }
                    }
                }
            }
        }.toString()
        return Http.sse(url, headers, body).mapNotNull { data ->
            val o = Http.parseObject(data) ?: return@mapNotNull null
            when ((o["type"] as? JsonPrimitive)?.contentOrNull) {
                "error" -> {
                    val err = o["error"] as? JsonObject
                    throw LlmException((err?.get("message") as? JsonPrimitive)?.contentOrNull ?: "Claude returned an error.")
                }
                "content_block_delta" -> {
                    val d = o["delta"] as? JsonObject ?: return@mapNotNull null
                    when ((d["type"] as? JsonPrimitive)?.contentOrNull) {
                        "text_delta" -> (d["text"] as? JsonPrimitive)?.contentOrNull?.let { Delta.Text(it) }
                        "thinking_delta" -> (d["thinking"] as? JsonPrimitive)?.contentOrNull?.let { Delta.Thinking(it) }
                        else -> null
                    }
                }
                else -> null
            }
        }
    }

    private val videoModelRx = Regex(
        """(?i)^(seedance|happywan|koray|seahorse|wan-|sora|veo|kling|runway|luma|minimax-video)"""
    )

    /** True when [model] is an async video-generation model (uses /v1/videos instead of /v1/chat/completions). */
    fun isVideoModel(model: String): Boolean = videoModelRx.containsMatchIn(model.trim())

    private val videoHttpClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(5, java.util.concurrent.TimeUnit.MINUTES)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private fun openWithSafeRedirects(req: okhttp3.Request): okhttp3.Response {
        var cur = req
        val origHost = cur.url.host.lowercase()
        repeat(6) {
            val resp = videoHttpClient.newCall(cur).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val loc = resp.header("Location")
                if (!loc.isNullOrBlank()) {
                    val nextUrl = cur.url.resolve(loc)
                    resp.close()
                    if (nextUrl != null) {
                        val b = okhttp3.Request.Builder().url(nextUrl).get().header("User-Agent", "Arin/1.94 (compatible; curl/8.0)")
                        if (nextUrl.host.lowercase() == origHost) {
                            cur.header("Authorization")?.let { b.header("Authorization", it) }
                        }
                        cur = b.build()
                        return@repeat
                    }
                }
            }
            return resp
        }
        return videoHttpClient.newCall(cur).execute()
    }

    private fun extractVideoUrl(obj: org.json.JSONObject?): String? {
        if (obj == null) return null
        for (k in listOf("video_url", "url", "download_url")) {
            val v = obj.optString(k, "").trim()
            if (v.startsWith("http://") || v.startsWith("https://")) return v
        }
        for (nest in listOf("output", "data", "video", "result")) {
            extractVideoUrl(obj.optJSONObject(nest))?.let { return it }
        }
        return null
    }

    /** Calls POST /v1/videos, polls GET /v1/videos/{id}, downloads MP4, and streams progress + playable path into chat. */
    private fun videoGenStream(baseUrl: String, key: String, model: String, turns: List<Turn>): Flow<Delta> =
        kotlinx.coroutines.flow.flow {
            val prompt = turns.lastOrNull { it.fromUser }?.text?.trim().orEmpty()
            if (prompt.isBlank()) throw LlmException("Describe the video you want to generate.")
            val trimmedBase = baseUrl.trim().trimEnd('/')
            val videosUrl = when {
                trimmedBase.endsWith("/videos", ignoreCase = true) -> trimmedBase
                trimmedBase.endsWith("/v1", ignoreCase = true) -> "$trimmedBase/videos"
                else -> "$trimmedBase/v1/videos"
            }
            val mLow = model.lowercase()
            val parsedSecs = Regex("""(?i)\b(\d{1,2})\s*(?:s|sec|secs|second|seconds)\b""").find(prompt)?.groupValues?.get(1)?.toIntOrNull() ?: 5
            val secs = when {
                mLow.contains("seedance-2.0") -> parsedSecs.coerceIn(4, 15)
                mLow.contains("seedance-2.5") -> parsedSecs.coerceIn(4, 30)
                else -> parsedSecs.coerceIn(2, 30)
            }
            val parsedRes = Regex("""(?i)\b(480p|720p|1080p|4k)\b""").find(prompt)?.groupValues?.get(1)?.lowercase() ?: "720p"
            val res = when {
                listOf("seedance-2.0-mini", "seedance-2.0-fast", "seedance-2.5-flash").any { mLow.contains(it) } ->
                    if (parsedRes in setOf("480p", "720p")) parsedRes else "720p"
                listOf("happywan", "koray", "seahorse", "wan-").any { mLow.contains(it) } ->
                    if (parsedRes in setOf("480p", "720p", "1080p")) parsedRes else "720p"
                else -> parsedRes
            }
            val ratio = when {
                Regex("""(?i)\b(9:16|vertical|portrait|reel|shorts|tiktok)\b""").containsMatchIn(prompt) -> "9:16"
                Regex("""(?i)\b(1:1|square)\b""").containsMatchIn(prompt) -> "1:1"
                else -> "16:9"
            }
            val auth = key.trim()
            val mediaType = "application/json; charset=utf-8".toMediaType()
            fun reqBuilder(url: String) = okhttp3.Request.Builder().url(url)
                .header("User-Agent", "Arin/1.94 (compatible; curl/8.0)")
                .apply { if (auth.isNotBlank()) header("Authorization", "Bearer $auth") }

            emit(Delta.Thinking("Generating ${secs}s $res video with $model via $videosUrl…\n"))
            val bodyJson = org.json.JSONObject()
                .put("model", model)
                .put("prompt", prompt)
                .put("seconds", secs)
                .put("resolution", res)
                .put("metadata", org.json.JSONObject().put("ratio", ratio))

            val submitObj = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                fun post(obj: org.json.JSONObject): Pair<Int, String> {
                    val r = reqBuilder(videosUrl).post(obj.toString().toRequestBody(mediaType)).build()
                    openWithSafeRedirects(r).use { resp ->
                        return resp.code to (resp.body?.string().orEmpty())
                    }
                }
                var (code, txt) = post(bodyJson)
                if (code == 400 && listOf("metadata", "unknown field", "unexpected", "ratio").any { txt.contains(it, ignoreCase = true) }) {
                    bodyJson.remove("metadata")
                    val retry = post(bodyJson)
                    code = retry.first; txt = retry.second
                }
                if (code !in 200..299) throw LlmException("Video API HTTP $code: ${txt.take(400)}")
                runCatching { org.json.JSONObject(txt) }.getOrElse { throw LlmException("Invalid JSON from video API: ${txt.take(200)}") }
            }

            val taskId = submitObj.optString("id", "").ifBlank { submitObj.optJSONObject("data")?.optString("id", "").orEmpty() }
            if (taskId.isBlank()) throw LlmException("Video API returned no task id: ${submitObj.toString().take(300)}")
            val statusUrl = "$videosUrl/$taskId"
            var curObj = submitObj
            var status = curObj.optString("status", "queued").lowercase()
            emit(Delta.Thinking("Task $taskId submitted ($status). Polling…\n"))

            for (attempt in 1..180) {
                if (status in setOf("completed", "succeeded", "done", "failed", "error", "cancelled", "canceled", "expired")) break
                kotlinx.coroutines.delay(5_000L)
                curObj = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    openWithSafeRedirects(reqBuilder(statusUrl).get().build()).use { resp ->
                        val txt = resp.body?.string().orEmpty()
                        if (resp.code !in 200..299) throw LlmException("Video poll HTTP ${resp.code}: ${txt.take(300)}")
                        org.json.JSONObject(txt)
                    }
                }
                status = curObj.optString("status", "").lowercase()
                if (attempt % 3 == 0) emit(Delta.Thinking("Still rendering ($status)…\n"))
            }
            if (status !in setOf("completed", "succeeded", "done")) {
                throw LlmException("Video generation $status: ${curObj.toString().take(350)}")
            }

            val dlUrl = extractVideoUrl(curObj) ?: "$statusUrl/content"
            emit(Delta.Thinking("Downloading video…\n"))
            val outFile = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val dir = java.io.File(com.arin.ArinApp.instance.filesDir, "videos").apply { mkdirs() }
                val f = java.io.File(dir, "video_${System.currentTimeMillis()}.mp4")
                openWithSafeRedirects(reqBuilder(dlUrl).get().build()).use { resp ->
                    if (resp.code !in 200..299) throw LlmException("Video download HTTP ${resp.code}")
                    resp.body?.byteStream()?.use { inp -> f.outputStream().use { out -> inp.copyTo(out) } }
                        ?: throw LlmException("Empty video response")
                }
                if (f.length() < 1024L) throw LlmException("Downloaded video file was empty (${f.length()} bytes)")
                f
            }
            emit(Delta.Text("Video ready ($model · ${secs}s · $res):\n${outFile.absolutePath}"))
        }
}
