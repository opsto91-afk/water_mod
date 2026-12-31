package org.levimc.zaphre.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ToolSchema(
    val name: String,
    val description: String,
    val parametersJson: JSONObject
)

sealed class AgentTurnItem {
    data class User(val text: String, val media: MediaAttachment.Item? = null) : AgentTurnItem()
    data class Assistant(
        val text: String,
        val toolCalls: List<ToolCallSpec> = emptyList(),
        val rawGeminiParts: JSONArray? = null
    ) : AgentTurnItem()
    data class ToolResult(
        val callId: String,
        val toolName: String,
        val output: String
    ) : AgentTurnItem()
}

data class ModelResponse(
    val text: String,
    val toolCalls: List<ToolCallSpec>,
    val rawGeminiParts: JSONArray? = null
)

/**
 * Multi-protocol LLM client supporting:
 *  - Google Gemini v1beta (native generateContent + functionDeclarations + thoughtSignature preservation)
 *  - Anthropic Claude v1/messages (native tool_use / tool_result)
 *  - Universal OpenAI-Compatible chat/completions (OpenRouter, OpenAI, DeepSeek, Groq, xAI, Mistral,
 *    Termux llama.cpp server, Ollama, LM Studio, PocketPal, or any custom endpoint)
 *  - Automatic `<tool_call>{...}</tool_call>` XML parser fallback for local GGUF / non-tool models.
 */
object AiApiClient {

    private fun validateCustomEndpoint(settings: ActiveAiSettings, requireModel: Boolean) {
        if (settings.providerId != "custom_openai" && !settings.providerId.startsWith("profile_")) return
        val url = normalizeBaseUrl(settings.baseUrl).toHttpUrlOrNull()
            ?: throw IOException("Enter a valid provider Base URL (for example https://provider.example/v1).")
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null)
            throw IOException("Base URL must not contain credentials, a query, or a fragment.")
        if (requireModel && settings.model.isBlank()) throw IOException("Enter the provider's exact Model ID.")
    }

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private class RateLimitException(val seconds: Long) : IOException("Provider rate limit reached. Retry after ${seconds}s.")
    private val keyCooldowns = java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var cooldownPrefs: android.content.SharedPreferences? = null
    fun initialize(context: android.content.Context) {
        cooldownPrefs = context.applicationContext.getSharedPreferences("peta_key_cooldowns", android.content.Context.MODE_PRIVATE)
    }
    private fun cooldownUntil(id: String): Long = maxOf(keyCooldowns[id] ?: 0L, cooldownPrefs?.getLong(id, 0L) ?: 0L)
    private fun saveCooldown(id: String, until: Long) {
        keyCooldowns[id] = until
        cooldownPrefs?.edit()?.putLong(id, until)?.apply()
    }
    private fun cooldownKey(settings: ActiveAiSettings, key: String): String {
        val bytes = java.security.MessageDigest.getInstance("SHA-256").digest((settings.providerId + "|" + settings.baseUrl + "|" + key).toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }
    private fun rateLimit(response: Response): RateLimitException {
        val header = response.header("Retry-After")?.trim()
        val seconds = header?.toLongOrNull()?.coerceAtLeast(1) ?: header?.let {
            runCatching {
                val format = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                format.timeZone = java.util.TimeZone.getTimeZone("GMT")
                val deadline = format.parse(it)?.time ?: return@runCatching 60L
                ((deadline - System.currentTimeMillis()).coerceAtLeast(0) / 1000L + 1).coerceAtLeast(1)
            }.getOrDefault(60L)
        } ?: 60L
        return RateLimitException(seconds)
    }

    /** Rotate only on explicit HTTP 429; no tool calls are executed or replayed here. */
    suspend fun chat(
        settings: ActiveAiSettings,
        systemPrompt: String,
        history: List<AgentTurnItem>,
        tools: List<ToolSchema>,
        onPartial: ((String) -> Unit)? = null,
        confirmKeySwitch: (suspend (Int) -> Boolean)? = null,
        awaitPermission: (suspend () -> Unit)? = null
    ): ModelResponse {
        val keys = (listOf(settings.apiKey) + settings.additionalKeys).filter { it.isNotBlank() }.distinct()
        if ((!settings.autoSwitchKeys && !settings.askSwitchKeys) || settings.preset.isLocal || keys.isEmpty()) {
            awaitPermission?.invoke()
            return chatOnce(settings, systemPrompt, history, tools, onPartial)
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val now = System.currentTimeMillis()
            val available = keys.filter { cooldownUntil(cooldownKey(settings, it)) <= now }
            if (available.isEmpty()) {
                val next = keys.minOf { cooldownUntil(cooldownKey(settings, it)) }
                if (!settings.autoSwitchKeys) throw IOException("All configured keys are cooling down. Retry after their cooldown.")
                val waitMs = (next - now).coerceAtLeast(1000L)
                onPartial?.invoke("Rate limit: waiting until ${java.util.Date(next)} before retrying the model request. Stop cancels the wait.")
                // Wake periodically to remain cancellable and account for wall-clock changes.
                kotlinx.coroutines.delay(waitMs.coerceAtMost(60_000L))
                continue
            }
            for (key in available) {
                currentCoroutineContext().ensureActive()
                awaitPermission?.invoke()
                if (keys.indexOf(key) > 0 && settings.askSwitchKeys && !settings.autoSwitchKeys) {
                    val approved = confirmKeySwitch?.invoke(keys.indexOf(key) + 1) ?: false
                    if (!approved) throw IOException("Key switch declined or unavailable. Retry when ready.")
                }
                try {
                    return chatOnce(settings.copy(apiKey = key), systemPrompt, history, tools, onPartial)
                } catch (e: RateLimitException) {
                    val nowMs = System.currentTimeMillis()
                    val remaining = Long.MAX_VALUE - nowMs
                    saveCooldown(cooldownKey(settings, key), if (e.seconds > remaining / 1000) Long.MAX_VALUE else nowMs + e.seconds * 1000)
                }
            }
            if (!settings.autoSwitchKeys) throw IOException("All available keys hit HTTP 429. Wait for their cooldown and retry; quotas may be shared.")
        }
    }

    private suspend fun chatOnce(
        settings: ActiveAiSettings,
        systemPrompt: String,
        history: List<AgentTurnItem>,
        tools: List<ToolSchema>,
        onPartial: ((String) -> Unit)? = null
    ): ModelResponse = withContext(Dispatchers.IO) {
        if (!settings.preset.isLocal && settings.providerId != "custom_openai" && settings.apiKey.isBlank()) {
            throw IOException("API key is empty for ${settings.preset.name}. Open the AI tab and paste your API key.")
        }

        validateCustomEndpoint(settings, requireModel = true)
        val media = history.filterIsInstance<AgentTurnItem.User>().mapNotNull { it.media }
        for (attachment in media) {
            val supported = when (settings.protocol) {
                ApiProtocol.GEMINI_NATIVE -> true
                ApiProtocol.OPENAI_COMPAT -> !settings.preset.isLocal && attachment.mime in setOf("image/jpeg", "image/png", "image/webp")
                ApiProtocol.ANTHROPIC_NATIVE -> attachment.mime in setOf("image/jpeg", "image/png", "image/webp", "application/pdf")
            }
            if (!supported) throw IOException("This provider/format combination is not supported. Use Gemini native or a compatible image-capable provider.")
        }
        val job = currentCoroutineContext()[Job]
        val usePromptXml = settings.toolCallMode == ToolCallMode.PROMPT_XML
        val effectiveSystem = if (usePromptXml && tools.isNotEmpty()) {
            systemPrompt + "\n\n" + buildXmlToolInstructions(tools)
        } else {
            systemPrompt
        }

        val nativeTools = if (usePromptXml) emptyList() else tools

        val resp = if (settings.providerId == "local_builtin") {
            val localSystem = systemPrompt + if (tools.isNotEmpty()) "\n\n" + buildCompactLocalToolInstructions(tools) else ""
            val localHistory = buildString {
                history.takeLast(6).forEach { turn ->
                    when (turn) {
                        is AgentTurnItem.User -> appendLine("User: ${turn.text.take(2000)}")
                        is AgentTurnItem.Assistant -> {
                            if (turn.text.isNotBlank()) appendLine("Assistant: ${turn.text.take(1000)}")
                            turn.toolCalls.forEach { appendLine("<tool_call>${JSONObject().put("name", it.name).put("arguments", it.args)}</tool_call>") }
                        }
                        is AgentTurnItem.ToolResult -> appendLine("<tool_result name=\"${turn.toolName}\">${turn.output.take(1500)}</tool_result>")
                    }
                }
                append("Assistant:")
            }
            ModelResponse(LocalLlama.generate(localSystem, localHistory, onPartial), emptyList())
        } else when (settings.protocol) {
            ApiProtocol.GEMINI_NATIVE -> callGemini(settings, effectiveSystem, history, nativeTools, job)
            ApiProtocol.ANTHROPIC_NATIVE -> callAnthropic(settings, effectiveSystem, history, nativeTools, job)
            ApiProtocol.OPENAI_COMPAT -> {
                try {
                    callOpenAiCompat(settings, effectiveSystem, history, nativeTools, job)
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (e is RateLimitException) throw e
                    // Auto-fallback to XML prompt tool mode if a local/reasoning model rejects `tools`
                    val msg = e.message.orEmpty().lowercase()
                    if (nativeTools.isNotEmpty() &&
                        ("tool" in msg || "function" in msg || "400" in msg || "not support" in msg)
                    ) {
                        val fallbackSys = systemPrompt + "\n\n" + buildXmlToolInstructions(tools)
                        callOpenAiCompat(settings, fallbackSys, history, emptyList(), job)
                    } else {
                        throw e
                    }
                }
            }
        }

        // If no structured tool call was returned, check for `<tool_call>{...}</tool_call>` blocks
        if (resp.toolCalls.isEmpty() && resp.text.contains("<tool_call>")) {
            val (cleanText, parsedCalls) = extractXmlToolCalls(resp.text)
            if (parsedCalls.isNotEmpty()) {
                return@withContext ModelResponse(cleanText, parsedCalls, resp.rawGeminiParts)
            }
        }
        resp
    }

    /** One explicit, billable generation probe using the primary key only. No tools or key rotation. */
    @OptIn(InternalCoroutinesApi::class)
    suspend fun probeModel(settings: ActiveAiSettings, model: String): String = withContext(Dispatchers.IO) {
        require(!settings.preset.isLocal && settings.providerId != "local_builtin") { "Online provider required" }
        validateCustomEndpoint(settings.copy(model = model), requireModel = true)
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", "Reply OK."))
        val rb = Request.Builder()
        val payload: JSONObject
        when (settings.protocol) {
            ApiProtocol.GEMINI_NATIVE -> {
                val clean = model.removePrefix("models/")
                require(clean.matches(Regex("[A-Za-z0-9._-]+"))) { "Unsupported model ID" }
                val url = "${settings.baseUrl.trimEnd('/')}/models/$clean:generateContent".toHttpUrlOrNull()
                    ?: throw IOException("Invalid endpoint")
                rb.url(url.newBuilder().addQueryParameter("key", settings.apiKey).build())
                payload = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "Reply OK.")))))
                    .put("generationConfig", JSONObject().put("maxOutputTokens", 32))
            }
            ApiProtocol.ANTHROPIC_NATIVE -> {
                rb.url("${normalizeBaseUrl(settings.baseUrl)}/messages").header("x-api-key", settings.apiKey).header("anthropic-version", "2023-06-01")
                payload = JSONObject().put("model", model).put("max_tokens", 32).put("messages", messages)
            }
            ApiProtocol.OPENAI_COMPAT -> {
                rb.url("${normalizeBaseUrl(settings.baseUrl)}/chat/completions")
                if (settings.apiKey.isNotBlank()) rb.header("Authorization", "Bearer ${settings.apiKey}")
                payload = JSONObject().put("model", model).put("max_tokens", 32).put("messages", messages)
            }
        }
        val client = httpClient.newBuilder().callTimeout(30, TimeUnit.SECONDS).followRedirects(false).build()
        val call = client.newCall(rb.post(payload.toString().toRequestBody(JSON_MEDIA)).build())
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { if (it != null) call.cancel() }
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) return@withContext "HTTP ${response.code}"
                val body = response.body?.source() ?: return@withContext "Inconclusive: empty response"
                body.request(1_000_001)
                if (body.buffer.size > 1_000_000) return@withContext "Inconclusive: response too large"
                val json = runCatching { JSONObject(body.readUtf8()) }.getOrNull() ?: return@withContext "Inconclusive: invalid response"
                val entries = when (settings.protocol) {
                    ApiProtocol.GEMINI_NATIVE -> json.optJSONArray("candidates")
                    ApiProtocol.ANTHROPIC_NATIVE -> json.optJSONArray("content")
                    ApiProtocol.OPENAI_COMPAT -> json.optJSONArray("choices")
                }
                if (entries != null && entries.length() > 0) "Available" else "Inconclusive: no response content"
            }
        } catch (e: IOException) {
            job?.ensureActive()
            "Inconclusive: network or timeout"
        } finally { handle?.dispose() }
    }

    suspend fun fetchAvailableModels(settings: ActiveAiSettings): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            validateCustomEndpoint(settings, requireModel = false)
            when (settings.protocol) {
                ApiProtocol.GEMINI_NATIVE -> {
                    require(settings.apiKey.isNotBlank()) { "Enter your Google Gemini API key first" }
                    val base = "${settings.baseUrl.trimEnd('/')}/models".toHttpUrlOrNull() ?: throw IOException("Invalid Gemini endpoint")
                    val models = mutableSetOf<String>()
                    val seen = mutableSetOf<String>()
                    var pageToken = ""
                    var pages = 0
                    do {
                        currentCoroutineContext().ensureActive()
                        if (++pages > 20) throw IOException("Model list exceeds 20 pages")
                        val url = base.newBuilder().addQueryParameter("key", settings.apiKey).addQueryParameter("pageSize", "100")
                            .apply { if (pageToken.isNotBlank()) addQueryParameter("pageToken", pageToken) }.build()
                        val req = Request.Builder().url(url).get().build()
                        val root = httpClient.newCall(req).execute().use { r ->
                            val source = r.body?.source() ?: throw IOException("Empty Gemini response")
                            source.request(2_000_001)
                            if (source.buffer.size > 2_000_000) throw IOException("Model response too large")
                            val body = source.readUtf8()
                            if (!r.isSuccessful) throw IOException("Gemini HTTP ${r.code}: ${extractApiError(body)}")
                            JSONObject(body)
                        }
                        val arr = root.optJSONArray("models") ?: JSONArray()
                        for (i in 0 until arr.length()) {
                            val m = arr.getJSONObject(i)
                            val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                            if ("generateContent" in methods) {
                                val name = m.optString("name").removePrefix("models/")
                                if (name.isNotBlank() && "embedding" !in name) models.add(name)
                            }
                        }
                        pageToken = root.optString("nextPageToken")
                        if (pageToken.isNotBlank() && !seen.add(pageToken)) throw IOException("Repeated model page token")
                    } while (pageToken.isNotBlank())
                    models.sortedDescending()
                }

                ApiProtocol.ANTHROPIC_NATIVE -> {
                    require(settings.apiKey.isNotBlank()) { "Enter your Anthropic API key first" }
                    val req = Request.Builder()
                        .url("${normalizeBaseUrl(settings.baseUrl)}/models")
                        .header("x-api-key", settings.apiKey)
                        .header("anthropic-version", "2023-06-01")
                        .get()
                        .build()
                    httpClient.newCall(req).execute().use { r ->
                        val body = r.body?.string().orEmpty()
                        if (!r.isSuccessful) throw IOException("Anthropic HTTP ${r.code}: ${extractApiError(body)}")
                        val arr = JSONObject(body).optJSONArray("data") ?: JSONArray()
                        List(arr.length()) { arr.getJSONObject(it).optString("id") }.filter { it.isNotBlank() }
                    }
                }

                ApiProtocol.OPENAI_COMPAT -> {
                    val rb = Request.Builder().url("${normalizeBaseUrl(settings.baseUrl)}/models").get()
                    if (settings.apiKey.isNotBlank()) {
                        rb.header("Authorization", "Bearer ${settings.apiKey}")
                    }
                    httpClient.newCall(rb.build()).execute().use { r ->
                        val body = r.body?.string().orEmpty()
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}: ${extractApiError(body)}")
                        val arr = JSONObject(body).optJSONArray("data") ?: JSONArray()
                        List(arr.length()) { arr.getJSONObject(it).optString("id") }
                            .filter { it.isNotBlank() }
                            .sorted()
                    }
                }
            }
        }
    }

    // Cancelling the agent must interrupt the in-flight socket, not merely the coroutine
    // waiting on OkHttp's blocking execute/body read. The callback is scoped to this call.
    @OptIn(InternalCoroutinesApi::class)
    private inline fun <T> executeChatRequest(request: Request, job: Job?, block: (Response) -> T): T {
        val call = httpClient.newCall(request)
        val handle = job?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) call.cancel()
        }
        try {
            job?.ensureActive()
            return call.execute().use(block)
        } catch (e: IOException) {
            // Socket cancellation surfaces as IOException; preserve coroutine cancellation.
            job?.ensureActive()
            throw e
        } finally {
            handle?.dispose()
        }
    }

    private fun callGemini(
        settings: ActiveAiSettings,
        systemPrompt: String,
        history: List<AgentTurnItem>,
        tools: List<ToolSchema>,
        job: Job?
    ): ModelResponse {
        val contents = JSONArray()
        var i = 0
        while (i < history.size) {
            when (val item = history[i]) {
                is AgentTurnItem.User -> {
                    contents.put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", item.text)).apply {
                            item.media?.let { media -> put(JSONObject().put("inline_data", JSONObject()
                                .put("mime_type", media.mime)
                                .put("data", android.util.Base64.encodeToString(media.bytes, android.util.Base64.NO_WRAP)))) }
                        })
                    })
                    i++
                }
                is AgentTurnItem.Assistant -> {
                    val parts = item.rawGeminiParts ?: JSONArray().apply {
                        if (item.text.isNotBlank()) put(JSONObject().put("text", item.text))
                        for (tc in item.toolCalls) {
                            put(JSONObject().apply {
                                put("functionCall", JSONObject().apply {
                                    put("name", tc.name)
                                    put("args", tc.args)
                                })
                                if (!tc.thoughtSignature.isNullOrEmpty()) {
                                    put("thoughtSignature", tc.thoughtSignature)
                                }
                            })
                        }
                    }
                    if (parts.length() > 0) {
                        contents.put(JSONObject().apply {
                            put("role", "model")
                            put("parts", parts)
                        })
                    }
                    i++
                }
                is AgentTurnItem.ToolResult -> {
                    // Group consecutive ToolResults into a single user functionResponse turn
                    val respParts = JSONArray()
                    while (i < history.size && history[i] is AgentTurnItem.ToolResult) {
                        val tr = history[i] as AgentTurnItem.ToolResult
                        if (tools.isEmpty()) {
                            respParts.put(JSONObject().put("text", "<tool_result name=\"${tr.toolName}\">\n${tr.output}\n</tool_result>"))
                        } else {
                            respParts.put(JSONObject().apply {
                                put("functionResponse", JSONObject().apply {
                                    put("name", tr.toolName)
                                    put("response", JSONObject().put("result", tr.output))
                                })
                            })
                        }
                        i++
                    }
                    contents.put(JSONObject().apply {
                        put("role", "user")
                        put("parts", respParts)
                    })
                }
            }
        }

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            })
            put("contents", contents)
            put("generationConfig", JSONObject().apply {
                put("temperature", settings.temperature.toDouble())
                put("maxOutputTokens", 8192)
            })
            if (tools.isNotEmpty()) {
                val decls = JSONArray()
                for (t in tools) {
                    decls.put(JSONObject().apply {
                        put("name", t.name)
                        put("description", t.description)
                        put("parameters", t.parametersJson)
                    })
                }
                put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
            }
        }

        val cleanModel = settings.model.removePrefix("models/")
        val url = "${settings.baseUrl}/models/$cleanModel:generateContent?key=${settings.apiKey}"
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        executeChatRequest(req, job) { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 429) throw rateLimit(resp)
                throw IOException("Gemini API ${resp.code}: ${extractApiError(raw)}")
            }
            val root = JSONObject(raw)
            val candidates = root.optJSONArray("candidates")
            if (candidates == null || candidates.length() == 0) {
                val block = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
                throw IOException("Gemini returned no candidates${if (block.isNotEmpty()) " ($block)" else ""}")
            }
            val contentObj = candidates.getJSONObject(0).optJSONObject("content")
            val parts = contentObj?.optJSONArray("parts") ?: JSONArray()

            val textSb = StringBuilder()
            val calls = mutableListOf<ToolCallSpec>()
            for (idx in 0 until parts.length()) {
                val p = parts.getJSONObject(idx)
                val isThought = p.optBoolean("thought", false)
                if (!isThought && p.has("text")) {
                    val t = p.optString("text")
                    if (t.isNotEmpty()) {
                        if (textSb.isNotEmpty()) textSb.append("\n")
                        textSb.append(t)
                    }
                }
                val fc = p.optJSONObject("functionCall")
                if (fc != null) {
                    calls.add(
                        ToolCallSpec(
                            id = "call_${UUID.randomUUID().toString().take(8)}",
                            name = fc.getString("name"),
                            args = fc.optJSONObject("args") ?: JSONObject(),
                            thoughtSignature = p.optString("thoughtSignature").takeIf { it.isNotEmpty() }
                        )
                    )
                }
            }
            return ModelResponse(textSb.toString().trim(), calls, parts)
        }
    }

    private fun callOpenAiCompat(
        settings: ActiveAiSettings,
        systemPrompt: String,
        history: List<AgentTurnItem>,
        tools: List<ToolSchema>,
        job: Job?
    ): ModelResponse {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))

        for (item in history) {
            when (item) {
                is AgentTurnItem.User -> {
                    val content: Any = item.media?.let { media -> JSONArray().put(JSONObject().put("type", "text").put("text", item.text))
                        .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:${media.mime};base64,${android.util.Base64.encodeToString(media.bytes, android.util.Base64.NO_WRAP)}"))) } ?: item.text
                    messages.put(JSONObject().put("role", "user").put("content", content))
                }
                is AgentTurnItem.Assistant -> {
                    if (tools.isEmpty()) {
                        val combined = buildString {
                            if (item.text.isNotBlank()) appendLine(item.text)
                            for (tc in item.toolCalls) {
                                append("<tool_call>")
                                append(JSONObject().put("name", tc.name).put("arguments", tc.args).toString())
                                appendLine("</tool_call>")
                            }
                        }.trim()
                        if (combined.isNotEmpty()) {
                            messages.put(JSONObject().put("role", "assistant").put("content", combined))
                        }
                    } else {
                        val m = JSONObject().put("role", "assistant")
                        if (item.text.isNotEmpty()) m.put("content", item.text) else m.put("content", JSONObject.NULL)
                        if (item.toolCalls.isNotEmpty()) {
                            val tcArr = JSONArray()
                            for (tc in item.toolCalls) {
                                tcArr.put(JSONObject().apply {
                                    put("id", tc.id)
                                    put("type", "function")
                                    put("function", JSONObject().apply {
                                        put("name", tc.name)
                                        put("arguments", tc.args.toString())
                                    })
                                })
                            }
                            m.put("tool_calls", tcArr)
                        }
                        messages.put(m)
                    }
                }
                is AgentTurnItem.ToolResult -> {
                    if (tools.isEmpty()) {
                        messages.put(
                            JSONObject()
                                .put("role", "user")
                                .put("content", "<tool_result name=\"${item.toolName}\">\n${item.output}\n</tool_result>")
                        )
                    } else {
                        messages.put(
                            JSONObject()
                                .put("role", "tool")
                                .put("tool_call_id", item.callId)
                                .put("name", item.toolName)
                                .put("content", item.output)
                        )
                    }
                }
            }
        }

        val payload = JSONObject().apply {
            put("model", settings.model)
            put("messages", messages)
            put("temperature", settings.temperature.toDouble())
            if (tools.isNotEmpty()) {
                val tArr = JSONArray()
                for (t in tools) {
                    tArr.put(JSONObject().apply {
                        put("type", "function")
                        put("function", JSONObject().apply {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", t.parametersJson)
                        })
                    })
                }
                put("tools", tArr)
                put("tool_choice", "auto")
            }
        }

        val rb = Request.Builder()
            .url("${normalizeBaseUrl(settings.baseUrl)}/chat/completions")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
        if (settings.apiKey.isNotBlank()) {
            rb.header("Authorization", "Bearer ${settings.apiKey}")
        }
        if ("openrouter.ai" in settings.baseUrl) {
            rb.header("HTTP-Referer", "https://github.com/LiteLDev/LeviLauncher-Android")
            rb.header("X-Title", "ZaphRE")
        }

        executeChatRequest(rb.build(), job) { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 429) throw rateLimit(resp)
                throw IOException("${settings.preset.name} HTTP ${resp.code}: ${extractApiError(raw)}")
            }
            val root = JSONObject(raw)
            val choices = root.optJSONArray("choices")
            if (choices == null || choices.length() == 0) {
                throw IOException("API returned empty choices: ${raw.take(240)}")
            }
            val msg = choices.getJSONObject(0).getJSONObject("message")
            val content = if (msg.isNull("content")) "" else msg.optString("content", "")
            val tcArr = msg.optJSONArray("tool_calls")
            val calls = mutableListOf<ToolCallSpec>()
            if (tcArr != null) {
                for (k in 0 until tcArr.length()) {
                    val tc = tcArr.getJSONObject(k)
                    val fn = tc.optJSONObject("function") ?: continue
                    val argStr = fn.optString("arguments", "{}")
                    val argObj = runCatching { JSONObject(argStr) }.getOrDefault(JSONObject())
                    calls.add(
                        ToolCallSpec(
                            id = tc.optString("id").ifBlank { "call_${UUID.randomUUID().toString().take(8)}" },
                            name = fn.getString("name"),
                            args = argObj
                        )
                    )
                }
            }
            return ModelResponse(content.trim(), calls)
        }
    }

    private fun callAnthropic(
        settings: ActiveAiSettings,
        systemPrompt: String,
        history: List<AgentTurnItem>,
        tools: List<ToolSchema>,
        job: Job?
    ): ModelResponse {
        val messages = JSONArray()
        var i = 0
        while (i < history.size) {
            when (val item = history[i]) {
                is AgentTurnItem.User -> {
                    val content: Any = item.media?.let { media -> JSONArray()
                        .put(JSONObject().put("type", "text").put("text", item.text))
                        .put(JSONObject().put("type", if (media.mime == "application/pdf") "document" else "image")
                            .put("source", JSONObject().put("type", "base64").put("media_type", media.mime).put("data", android.util.Base64.encodeToString(media.bytes, android.util.Base64.NO_WRAP)))) } ?: item.text
                    messages.put(JSONObject().put("role", "user").put("content", content))
                    i++
                }
                is AgentTurnItem.Assistant -> {
                    val blocks = JSONArray()
                    if (item.text.isNotBlank()) {
                        blocks.put(JSONObject().put("type", "text").put("text", item.text))
                    }
                    for (tc in item.toolCalls) {
                        blocks.put(JSONObject().apply {
                            put("type", "tool_use")
                            put("id", tc.id)
                            put("name", tc.name)
                            put("input", tc.args)
                        })
                    }
                    if (blocks.length() > 0) {
                        messages.put(JSONObject().put("role", "assistant").put("content", blocks))
                    }
                    i++
                }
                is AgentTurnItem.ToolResult -> {
                    val blocks = JSONArray()
                    while (i < history.size && history[i] is AgentTurnItem.ToolResult) {
                        val tr = history[i] as AgentTurnItem.ToolResult
                        blocks.put(JSONObject().apply {
                            put("type", "tool_result")
                            put("tool_use_id", tr.callId)
                            put("content", tr.output)
                        })
                        i++
                    }
                    messages.put(JSONObject().put("role", "user").put("content", blocks))
                }
            }
        }

        val payload = JSONObject().apply {
            put("model", settings.model)
            put("max_tokens", 8192)
            put("system", systemPrompt)
            put("temperature", settings.temperature.toDouble().coerceAtMost(1.0))
            put("messages", messages)
            if (tools.isNotEmpty()) {
                val tArr = JSONArray()
                for (t in tools) {
                    tArr.put(JSONObject().apply {
                        put("name", t.name)
                        put("description", t.description)
                        put("input_schema", t.parametersJson)
                    })
                }
                put("tools", tArr)
            }
        }

        val req = Request.Builder()
            .url("${settings.baseUrl}/messages")
            .header("x-api-key", settings.apiKey)
            .header("anthropic-version", "2023-06-01")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        executeChatRequest(req, job) { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                if (resp.code == 429) throw rateLimit(resp)
                throw IOException("Claude HTTP ${resp.code}: ${extractApiError(raw)}")
            }
            val root = JSONObject(raw)
            val content = root.optJSONArray("content") ?: JSONArray()
            val textSb = StringBuilder()
            val calls = mutableListOf<ToolCallSpec>()
            for (idx in 0 until content.length()) {
                val b = content.getJSONObject(idx)
                when (b.optString("type")) {
                    "text" -> {
                        val t = b.optString("text")
                        if (t.isNotEmpty()) {
                            if (textSb.isNotEmpty()) textSb.append("\n")
                            textSb.append(t)
                        }
                    }
                    "tool_use" -> {
                        calls.add(
                            ToolCallSpec(
                                id = b.optString("id").ifBlank { "toolu_${UUID.randomUUID().toString().take(8)}" },
                                name = b.getString("name"),
                                args = b.optJSONObject("input") ?: JSONObject()
                            )
                        )
                    }
                }
            }
            return ModelResponse(textSb.toString().trim(), calls)
        }
    }

    // Keep the complete argument names and types, but not the verbose online tool manual.
    // Every token here consumes the local model's limited context on every agent step.
    private fun buildCompactLocalToolInstructions(tools: List<ToolSchema>): String = buildString {
        appendLine("Call a tool using <tool_call>{\"name\":\"tool_name\",\"arguments\":{...}}</tool_call>. Wait for the tool result. Tools (argument:type; required marked *):")
        for (tool in tools) {
            val props = tool.parametersJson.optJSONObject("properties") ?: JSONObject()
            val required = tool.parametersJson.optJSONArray("required")
            val names = props.keys().asSequence().toList()
            append(tool.name).append('(')
            append(names.joinToString(", ") { name ->
                val prop = props.optJSONObject(name)
                val type = prop?.optString("type", "value") ?: "value"
                val itemType = if (type == "array") "<" + (prop?.optJSONObject("items")?.optString("type", "value") ?: "value") + ">" else ""
                val mandatory = required != null && (0 until required.length()).any { required.optString(it) == name }
                name + if (mandatory) "*:" + type + itemType else ":" + type + itemType
            })
            append(") ").appendLine(tool.description.take(140))
        }
        appendLine("Use get_env_status before RE. Do not invent results. For ordinary chat answer directly.")
    }

    private fun buildXmlToolInstructions(tools: List<ToolSchema>): String = buildString {
        appendLine("## Tool Calling Format")
        appendLine("To invoke a tool, emit one or more blocks using EXACT JSON inside `<tool_call>...</tool_call>`:")
        appendLine("<tool_call>{\"name\": \"tool_name\", \"arguments\": {\"arg\": \"value\"}}</tool_call>")
        appendLine("Wait for `<tool_result>` before giving your final answer. Available tools:")
        for (t in tools) {
            append("- ").append(t.name).append(": ").append(t.description)
                .append(" | schema=").appendLine(t.parametersJson.toString())
        }
    }

    private val XML_TOOL_REGEX = Regex("<tool_call>\\s*(\\{[\\s\\S]*?\\})\\s*</tool_call>")

    private fun extractXmlToolCalls(text: String): Pair<String, List<ToolCallSpec>> {
        val calls = mutableListOf<ToolCallSpec>()
        for (m in XML_TOOL_REGEX.findAll(text)) {
            runCatching {
                val obj = JSONObject(m.groupValues[1])
                val name = obj.optString("name")
                val args = obj.optJSONObject("arguments") ?: obj.optJSONObject("args") ?: JSONObject()
                if (name.isNotBlank()) {
                    calls.add(
                        ToolCallSpec(
                            id = "xml_${UUID.randomUUID().toString().take(8)}",
                            name = name,
                            args = args
                        )
                    )
                }
            }
        }
        val clean = text.replace(XML_TOOL_REGEX, "").trim()
        return clean to calls
    }

    private fun extractApiError(body: String): String {
        if (body.isBlank()) return "empty error response"
        return runCatching {
            val j = JSONObject(body)
            j.optJSONObject("error")?.optString("message")
                ?.takeIf { it.isNotBlank() }
                ?: j.optString("message").takeIf { it.isNotBlank() }
                ?: body.take(300)
        }.getOrDefault(body.take(300))
    }
}
