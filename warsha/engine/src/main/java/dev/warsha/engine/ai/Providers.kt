package dev.warsha.engine.ai

import dev.warsha.engine.CancelToken
import dev.warsha.engine.json.Json
import dev.warsha.engine.json.asArr
import dev.warsha.engine.json.asObj
import dev.warsha.engine.json.long
import dev.warsha.engine.json.str
import java.net.URLEncoder

private fun parseArgs(json: String): Pair<Map<String, Any?>, Boolean> {
	if (json.isBlank()) return emptyMap<String, Any?>() to false
	val v = runCatching { Json.parse(json) }.getOrNull()
	return if (v is Map<*, *>) v.asObj() to false else emptyMap<String, Any?>() to true
}

/** Anthropic Messages API. */
class AnthropicProvider(apiKey: String, baseUrl: String = "https://api.anthropic.com") : AiProvider {
	override val id = "anthropic"
	private val http = Http(baseUrl, mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01"))

	override fun listModels(cancel: CancelToken): List<String> =
		http.get("/v1/models?limit=100", cancel).asObj()["data"].asArr().mapNotNull { it.asObj().str("id") }

	override fun complete(request: AiRequest, cancel: CancelToken, onText: (String) -> Unit): AiResponse {
		val body = mapOf(
			"model" to request.model, "max_tokens" to request.maxTokens, "stream" to true,
			// Tools and system come before messages in the cache prefix, so one marker here covers both.
			"system" to listOf(mapOf("type" to "text", "text" to request.system, "cache_control" to mapOf("type" to "ephemeral"))),
			"tools" to request.tools.map { mapOf("name" to it.name, "description" to it.description, "input_schema" to it.parameters) },
			"messages" to request.messages.map(::encode),
		)
		val blocks = sortedMapOf<Long, MutableMap<String, Any?>>()
		val partial = HashMap<Long, StringBuilder>()
		var input = 0L
		var cached = 0L
		var output = 0L
		var stop: String? = null
		var finished = false
		http.stream("/v1/messages", body, cancel) { e ->
			val index = e.long("index") ?: 0
			when (e.str("type")) {
				"message_start" -> e["message"].asObj()["usage"].asObj().let { u ->
					cached = u.long("cache_read_input_tokens") ?: 0
					input = (u.long("input_tokens") ?: 0) + cached + (u.long("cache_creation_input_tokens") ?: 0)
					output = u.long("output_tokens") ?: 0
				}
				"content_block_start" -> blocks[index] = LinkedHashMap(e["content_block"].asObj())
				"content_block_delta" -> {
					val b = blocks.getOrPut(index) { linkedMapOf("type" to "text", "text" to "") }
					val d = e["delta"].asObj()
					fun append(key: String) { b[key] = (b[key] as? String).orEmpty() + d.str(key).orEmpty() }
					when (d.str("type")) {
						"text_delta" -> { append("text"); onText(d.str("text").orEmpty()) }
						"input_json_delta" -> partial.getOrPut(index) { StringBuilder() }.append(d.str("partial_json").orEmpty())
						"thinking_delta" -> append("thinking")
						"signature_delta" -> append("signature")
					}
				}
				"message_delta" -> {
					stop = e["delta"].asObj().str("stop_reason") ?: stop
					output = e["usage"].asObj().long("output_tokens") ?: output
				}
				"message_stop" -> finished = true
				"error" -> e["error"].asObj().let { throw AiException(it.str("message") ?: "Stream error", retryable = it.str("type") in setOf("overloaded_error", "api_error", "rate_limit_error")) }
			}
		}
		if (!finished) throw AiException("The response stream ended early", retryable = true)

		val calls = ArrayList<ToolCall>()
		for ((i, b) in blocks) if (b.str("type") == "tool_use") {
			val (args, bad) = parseArgs(partial[i]?.toString().orEmpty())
			b["input"] = args
			calls.add(ToolCall(b.str("id")!!, b.str("name")!!, args, bad))
		}
		val text = blocks.values.filter { it.str("type") == "text" }.joinToString("") { it.str("text").orEmpty() }
		// The API rejects empty text blocks when they are sent back.
		val raw = blocks.values.filterNot { it.str("type") == "text" && it.str("text").isNullOrEmpty() }
		val reason = when (stop) {
			"tool_use" -> StopReason.TOOL_USE
			"max_tokens", "model_context_window_exceeded" -> StopReason.MAX_TOKENS
			"refusal" -> StopReason.REFUSED
			else -> StopReason.END
		}
		return AiResponse(Message(Author.ASSISTANT, text, calls, raw = raw.ifEmpty { null }, rawProvider = id), Usage(input, output, cached), reason)
	}

	private fun encode(m: Message): Map<String, Any?> {
		val content: Any? = when {
			m.author == Author.ASSISTANT && m.rawProvider == id && m.raw != null -> m.raw
			m.author == Author.ASSISTANT -> buildList {
				if (m.text.isNotBlank()) add(mapOf("type" to "text", "text" to m.text))
				m.toolCalls.forEach { add(mapOf("type" to "tool_use", "id" to it.id, "name" to it.name, "input" to it.args)) }
				if (isEmpty()) add(mapOf("type" to "text", "text" to "(no output)"))
			}
			else -> buildList {
				m.toolResults.forEach { add(mapOf("type" to "tool_result", "tool_use_id" to it.callId, "content" to it.content.ifEmpty { "(empty)" }, "is_error" to it.isError)) }
				if (m.text.isNotBlank()) add(mapOf("type" to "text", "text" to m.text))
			}
		}
		return mapOf("role" to if (m.author == Author.USER) "user" else "assistant", "content" to content)
	}
}

/** OpenAI Chat Completions, also spoken by OpenRouter, Ollama, llama.cpp server and others. */
class OpenAiProvider(
	apiKey: String?,
	baseUrl: String = "https://api.openai.com/v1",
	override val id: String = "openai",
	/** Older compatible servers only know max_tokens. */
	private val legacyMaxTokens: Boolean = false,
) : AiProvider {
	private val http = Http(baseUrl, if (apiKey.isNullOrBlank()) emptyMap() else mapOf("Authorization" to "Bearer $apiKey"))

	override fun listModels(cancel: CancelToken): List<String> =
		http.get("/models", cancel).asObj()["data"].asArr().mapNotNull { it.asObj().str("id") }.sorted()

	override fun complete(request: AiRequest, cancel: CancelToken, onText: (String) -> Unit): AiResponse {
		val messages = ArrayList<Map<String, Any?>>()
		messages.add(mapOf("role" to "system", "content" to request.system))
		for (m in request.messages) {
			if (m.author == Author.ASSISTANT) {
				messages.add(buildMap {
					put("role", "assistant")
					put("content", m.text.ifEmpty { if (m.toolCalls.isEmpty()) "(no output)" else null })
					if (m.toolCalls.isNotEmpty()) put("tool_calls", m.toolCalls.map {
						mapOf("id" to it.id, "type" to "function", "function" to mapOf("name" to it.name, "arguments" to Json.write(it.args)))
					})
				})
			} else {
				m.toolResults.forEach { messages.add(mapOf("role" to "tool", "tool_call_id" to it.callId, "content" to it.content)) }
				if (m.text.isNotBlank()) messages.add(mapOf("role" to "user", "content" to m.text))
			}
		}
		val body = buildMap {
			put("model", request.model)
			put("messages", messages)
			put("stream", true)
			put("stream_options", mapOf("include_usage" to true))
			put(if (legacyMaxTokens) "max_tokens" else "max_completion_tokens", request.maxTokens)
			if (request.tools.isNotEmpty()) put("tools", request.tools.map {
				mapOf("type" to "function", "function" to mapOf("name" to it.name, "description" to it.description, "parameters" to it.parameters))
			})
		}

		class Partial(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
		val text = StringBuilder()
		val calls = sortedMapOf<Long, Partial>()
		var usage = Usage()
		var finish: String? = null
		http.stream("/chat/completions", body, cancel) { e ->
			e["error"]?.let { throw AiException(it.asObj().str("message") ?: "Stream error", retryable = true) }
			(e["usage"] as? Map<*, *>)?.asObj()?.let { u ->
				usage = Usage(u.long("prompt_tokens") ?: 0, u.long("completion_tokens") ?: 0, u["prompt_tokens_details"].asObj().long("cached_tokens") ?: 0)
			}
			val choice = e["choices"].asArr().firstOrNull().asObj()
			finish = choice.str("finish_reason") ?: finish
			val d = choice["delta"].asObj()
			d.str("content")?.let { text.append(it); onText(it) }
			for (c in d["tool_calls"].asArr().map { it.asObj() }) {
				val p = calls.getOrPut(c.long("index") ?: calls.size.toLong()) { Partial() }
				c.str("id")?.let { p.id = it }
				val f = c["function"].asObj()
				f.str("name")?.let { p.name += it }
				f.str("arguments")?.let { p.args.append(it) }
			}
		}
		if (finish == null) throw AiException("The response stream ended early", retryable = true)
		val toolCalls = calls.map { (i, p) -> parseArgs(p.args.toString()).let { (a, bad) -> ToolCall(p.id.ifEmpty { "call_$i" }, p.name, a, bad) } }
		val reason = when {
			finish == "length" -> StopReason.MAX_TOKENS
			finish == "content_filter" -> StopReason.REFUSED
			toolCalls.isNotEmpty() -> StopReason.TOOL_USE
			else -> StopReason.END
		}
		return AiResponse(Message(Author.ASSISTANT, text.toString(), toolCalls), usage, reason)
	}
}

/** Google Gemini generateContent API. */
class GeminiProvider(apiKey: String, baseUrl: String = "https://generativelanguage.googleapis.com/v1beta") : AiProvider {
	override val id = "gemini"
	private val http = Http(baseUrl, mapOf("x-goog-api-key" to apiKey))

	override fun listModels(cancel: CancelToken): List<String> = http.get("/models?pageSize=200", cancel).asObj()["models"].asArr().map { it.asObj() }
		.filter { "generateContent" in it["supportedGenerationMethods"].asArr() }.mapNotNull { it.str("name")?.removePrefix("models/") }

	override fun complete(request: AiRequest, cancel: CancelToken, onText: (String) -> Unit): AiResponse {
		val body = buildMap {
			put("systemInstruction", mapOf("parts" to listOf(mapOf("text" to request.system))))
			put("contents", request.messages.map(::encode))
			put("generationConfig", mapOf("maxOutputTokens" to request.maxTokens))
			if (request.tools.isNotEmpty()) put("tools", listOf(mapOf("functionDeclarations" to request.tools.map {
				mapOf("name" to it.name, "description" to it.description, "parameters" to it.parameters)
			})))
		}
		val parts = ArrayList<MutableMap<String, Any?>>()
		var usage = Usage()
		var finish: String? = null
		var blocked: String? = null
		http.stream("/models/${URLEncoder.encode(request.model, "UTF-8")}:streamGenerateContent?alt=sse", body, cancel) { e ->
			e["error"]?.let { throw AiException(it.asObj().str("message") ?: "Stream error", retryable = true) }
			blocked = e["promptFeedback"].asObj().str("blockReason") ?: blocked
			e["usageMetadata"].asObj().let { u ->
				u.long("promptTokenCount")?.let {
					usage = Usage(it, (u.long("candidatesTokenCount") ?: 0) + (u.long("thoughtsTokenCount") ?: 0), u.long("cachedContentTokenCount") ?: 0)
				}
			}
			val cand = e["candidates"].asArr().firstOrNull().asObj()
			finish = cand.str("finishReason") ?: finish
			for (p in cand["content"].asObj()["parts"].asArr().map { it.asObj() }) {
				val t = p.str("text")
				if (t != null && p["thought"] != true) onText(t)
				val last = parts.lastOrNull()
				// Join streamed text, but never across a signature: signatures are tied to their own part.
				if (t != null && last?.get("text") is String && "thoughtSignature" !in last && last["thought"] == p["thought"]) {
					last["text"] = last["text"] as String + t
					p["thoughtSignature"]?.let { last["thoughtSignature"] = it }
				} else parts.add(LinkedHashMap(p))
			}
		}
		if (blocked != null) return AiResponse(Message(Author.ASSISTANT, "Blocked: $blocked"), usage, StopReason.REFUSED)
		if (finish == null) throw AiException("The response stream ended early", retryable = true)
		if (finish == "MALFORMED_FUNCTION_CALL") throw AiException("The model produced a malformed tool call", retryable = true)
		val calls = parts.filter { "functionCall" in it }.mapIndexed { i, p ->
			p["functionCall"].asObj().let { ToolCall(it.str("id") ?: "$LOCAL_ID$i", it.str("name")!!, it["args"].asObj()) }
		}
		val text = parts.filter { it["thought"] != true }.joinToString("") { it.str("text").orEmpty() }
		val reason = when {
			finish == "MAX_TOKENS" -> StopReason.MAX_TOKENS
			calls.isNotEmpty() -> StopReason.TOOL_USE
			finish == "STOP" -> StopReason.END
			else -> StopReason.REFUSED
		}
		return AiResponse(Message(Author.ASSISTANT, text, calls, raw = parts.ifEmpty { null }, rawProvider = id), usage, reason)
	}

	private fun encode(m: Message): Map<String, Any?> {
		val parts: Any? = when {
			m.author == Author.ASSISTANT && m.rawProvider == id && m.raw != null -> m.raw
			m.author == Author.ASSISTANT -> buildList {
				add(mapOf("text" to m.text.ifEmpty { "(tool call)" }))
				m.toolCalls.forEach { add(mapOf("functionCall" to mapOf("name" to it.name, "args" to it.args))) }
			}
			else -> buildList {
				m.toolResults.forEach { r ->
					add(mapOf("functionResponse" to buildMap {
						if (!r.callId.startsWith(LOCAL_ID)) put("id", r.callId)
						put("name", r.name)
						put("response", mapOf((if (r.isError) "error" else "result") to r.content))
					}))
				}
				if (m.text.isNotBlank()) add(mapOf("text" to m.text))
			}
		}
		return mapOf("role" to if (m.author == Author.USER) "user" else "model", "parts" to parts)
	}

	private companion object {
		const val LOCAL_ID = "local-"
	}
}
