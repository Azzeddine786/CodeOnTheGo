package dev.warsha.engine.ai

import dev.warsha.engine.CancelToken
import dev.warsha.engine.json.asArr
import dev.warsha.engine.json.asObj
import dev.warsha.engine.json.bool
import dev.warsha.engine.json.str

enum class Author { USER, ASSISTANT }

/** @property malformed the provider sent arguments that are not valid JSON, usually because output was cut off. */
data class ToolCall(val id: String, val name: String, val args: Map<String, Any?>, val malformed: Boolean = false)

data class ToolResult(val callId: String, val name: String, val content: String, val isError: Boolean = false)

/**
 * Provider-neutral message. [raw] keeps the assistant turn exactly as the provider sent it, because
 * Anthropic thinking blocks and Gemini thought signatures must be returned unmodified.
 */
data class Message(
	val author: Author,
	val text: String = "",
	val toolCalls: List<ToolCall> = emptyList(),
	val toolResults: List<ToolResult> = emptyList(),
	val raw: Any? = null,
	val rawProvider: String? = null,
) {
	fun toJson(): Map<String, Any?> = mapOf(
		"author" to author.name, "text" to text,
		"calls" to toolCalls.map { mapOf("id" to it.id, "name" to it.name, "args" to it.args, "malformed" to it.malformed) },
		"results" to toolResults.map { it.toJson() }, "raw" to raw, "rawProvider" to rawProvider,
	)

	companion object {
		fun fromJson(v: Any?): Message = v.asObj().let { m ->
			Message(
				Author.valueOf(m.str("author")!!), m.str("text").orEmpty(),
				m["calls"].asArr().map { it.asObj() }.map { ToolCall(it.str("id")!!, it.str("name")!!, it["args"].asObj(), it.bool("malformed") == true) },
				m["results"].asArr().map { toolResult(it) }, m["raw"], m.str("rawProvider"),
			)
		}

		fun toolResult(v: Any?) = v.asObj().let { ToolResult(it.str("callId")!!, it.str("name")!!, it.str("content")!!, it.bool("isError") == true) }
	}
}

fun ToolResult.toJson() = mapOf("callId" to callId, "name" to name, "content" to content, "isError" to isError)

/** @property parameters JSON Schema of type object. */
data class ToolSpec(val name: String, val description: String, val parameters: Map<String, Any?>)

data class AiRequest(val model: String, val system: String, val messages: List<Message>, val tools: List<ToolSpec>, val maxTokens: Int = 8192)

/** @property input total prompt tokens, of which [cached] were served from the provider's cache. */
data class Usage(val input: Long = 0, val output: Long = 0, val cached: Long = 0) {
	operator fun plus(o: Usage) = Usage(input + o.input, output + o.output, cached + o.cached)
	val total get() = input + output
}

enum class StopReason { END, TOOL_USE, MAX_TOKENS, REFUSED }

data class AiResponse(val message: Message, val usage: Usage, val stop: StopReason)

class AiException(message: String, val status: Int? = null, val retryable: Boolean = false, val retryAfterMs: Long? = null, cause: Throwable? = null) :
	RuntimeException(message, cause)

interface AiProvider {
	val id: String
	fun complete(request: AiRequest, cancel: CancelToken, onText: (String) -> Unit = {}): AiResponse
	fun listModels(cancel: CancelToken): List<String>
}
