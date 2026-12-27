package dev.warsha.engine

import com.sun.net.httpserver.HttpServer
import dev.warsha.engine.ai.AiException
import dev.warsha.engine.ai.AiProvider
import dev.warsha.engine.ai.AiRequest
import dev.warsha.engine.ai.AnthropicProvider
import dev.warsha.engine.ai.Author
import dev.warsha.engine.ai.GeminiProvider
import dev.warsha.engine.ai.Message
import dev.warsha.engine.ai.OpenAiProvider
import dev.warsha.engine.ai.StopReason
import dev.warsha.engine.ai.ToolResult
import dev.warsha.engine.ai.ToolSpec
import dev.warsha.engine.ai.Usage
import dev.warsha.engine.json.Json
import dev.warsha.engine.json.asArr
import dev.warsha.engine.json.asObj
import dev.warsha.engine.json.str
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Replays documented wire formats from a local HTTP server; no real provider is contacted. */
class ProvidersTest {
	private class Hit(val path: String, val headers: Map<String, String>, val body: Map<String, Any?>)
	private class Reply(val status: Int, val body: String, val headers: Map<String, String> = emptyMap(), val delayMs: Long = 0)

	private val hits = CopyOnWriteArrayList<Hit>()
	private val replies = CopyOnWriteArrayList<Reply>()
	private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
		executor = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
		createContext("/") { x ->
			val text = x.requestBody.bufferedReader().readText()
			hits.add(Hit(x.requestURI.toString(), x.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }, if (text.isEmpty()) emptyMap() else Json.parse(text).asObj()))
			val r = replies.removeAt(0)
			r.headers.forEach { (k, v) -> x.responseHeaders.add(k, v) }
			x.sendResponseHeaders(r.status, 0)
			runCatching { x.responseBody.use { it.write(": keep-alive\n\n".toByteArray()); it.flush(); Thread.sleep(r.delayMs); it.write(r.body.toByteArray()) } }
		}
		start()
	}
	private val base = "http://127.0.0.1:${server.address.port}"
	private val tool = ToolSpec("read_file", "Read", mapOf("type" to "object", "properties" to mapOf("path" to mapOf("type" to "string"))))
	private fun ask(vararg m: Message) = AiRequest("some-model", "SYSTEM", m.toList(), listOf(tool), 1000)
	private val hello = Message(Author.USER, "hello")
	private fun sse(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

	@After fun close() = server.stop(0)

	/** A full turn: stream a tool call, send the result back, and check what the second request contains. */
	private fun turn(p: AiProvider, first: String, second: String): Pair<List<String>, Map<String, Any?>> {
		replies.add(Reply(200, first))
		replies.add(Reply(200, second))
		val text = ArrayList<String>()
		val r = p.complete(ask(hello), CancelToken()) { text.add(it) }
		assertEquals(StopReason.TOOL_USE, r.stop)
		assertEquals("read_file", r.message.toolCalls.single().name)
		assertEquals(mapOf("path" to "a.kt"), r.message.toolCalls.single().args)
		assertEquals("Reading", r.message.text)
		// The message must survive the checkpoint format before it is replayed.
		val restored = Message.fromJson(Json.parse(Json.write(r.message.toJson())))
		val call = restored.toolCalls.single()
		val done = p.complete(ask(hello, restored, Message(Author.USER, toolResults = listOf(ToolResult(call.id, call.name, "class A")))), CancelToken())
		assertEquals(StopReason.END, done.stop)
		assertEquals(Usage(120, 30, 100), r.usage)
		return text to hits[1].body
	}

	@Test fun anthropicTurnKeepsThinkingBlocks() {
		val (text, second) = turn(
			AnthropicProvider("KEY", base),
			sse(
				"""{"type":"message_start","message":{"usage":{"input_tokens":20,"cache_read_input_tokens":100,"output_tokens":1}}}""",
				"""{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
				"""{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hmm"}}""",
				"""{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"SIG"}}""",
				"""{"type":"ping"}""",
				"""{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
				"""{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Read"}}""",
				"""{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"ing"}}""",
				"""{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_1","name":"read_file","input":{}}}""",
				"""{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"path\":"}}""",
				"""{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"a.kt\"}"}}""",
				"""{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":30}}""",
				"""{"type":"message_stop"}""",
			),
			sse("""{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":5}}""", """{"type":"message_stop"}"""),
		)
		assertEquals(listOf("Read", "ing"), text)
		assertEquals("/v1/messages", hits[0].path)
		assertEquals("KEY", hits[0].headers["x-api-key"])
		assertEquals("2023-06-01", hits[0].headers["anthropic-version"])
		val m = second["messages"].asArr().map { it.asObj() }
		assertEquals(listOf("user", "assistant", "user"), m.map { it.str("role") })
		val blocks = m[1]["content"].asArr().map { it.asObj() }
		assertEquals(mapOf("type" to "thinking", "thinking" to "hmm", "signature" to "SIG"), blocks[0])
		assertEquals(mapOf("path" to "a.kt"), blocks[2]["input"])
		assertEquals("toolu_1", m[2]["content"].asArr().first().asObj().str("tool_use_id"))
	}

	@Test fun openAiTurn() {
		val (text, second) = turn(
			OpenAiProvider("KEY", base),
			sse(
				"""{"choices":[{"index":0,"delta":{"role":"assistant","content":"Read"},"finish_reason":null}]}""",
				"""{"choices":[{"index":0,"delta":{"content":"ing"}}]}""",
				"""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call_9","type":"function","function":{"name":"read_file","arguments":""}}]}}]}""",
				"""{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"{\"path\":\"a.kt\"}"}}]}}]}""",
				"""{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
				"""{"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":30,"prompt_tokens_details":{"cached_tokens":100}}}""", "[DONE]",
			),
			sse("""{"choices":[{"delta":{"content":"ok"},"finish_reason":"stop"}]}""", "[DONE]"),
		)
		assertEquals(listOf("Read", "ing"), text)
		assertEquals("/chat/completions", hits[0].path)
		assertEquals("Bearer KEY", hits[0].headers["authorization"])
		val m = second["messages"].asArr().map { it.asObj() }
		assertEquals(listOf("system", "user", "assistant", "tool"), m.map { it.str("role") })
		assertEquals("call_9", m[3].str("tool_call_id"))
		assertEquals("""{"path":"a.kt"}""", m[2]["tool_calls"].asArr().first().asObj()["function"].asObj().str("arguments"))
	}

	@Test fun geminiTurnReturnsThoughtSignature() {
		val (text, second) = turn(
			GeminiProvider("KEY", base),
			sse(
				"""{"candidates":[{"content":{"role":"model","parts":[{"text":"Read"}]}}]}""",
				"""{"candidates":[{"content":{"role":"model","parts":[{"text":"ing"}]}}]}""",
				"""{"candidates":[{"content":{"role":"model","parts":[{"functionCall":{"name":"read_file","args":{"path":"a.kt"}},"thoughtSignature":"SIG"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":120,"candidatesTokenCount":10,"thoughtsTokenCount":20,"cachedContentTokenCount":100}}""",
			),
			sse("""{"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}"""),
		)
		assertEquals(listOf("Read", "ing"), text)
		assertFalse("the key must not be in the URL", "KEY" in hits[0].path)
		assertEquals("/models/some-model:streamGenerateContent?alt=sse", hits[0].path)
		val c = second["contents"].asArr().map { it.asObj() }
		assertEquals(listOf("user", "model", "user"), c.map { it.str("role") })
		val parts = c[1]["parts"].asArr().map { it.asObj() }
		assertEquals("Reading", parts[0].str("text"))
		assertEquals("SIG", parts[1].str("thoughtSignature"))
		val fr = c[2]["parts"].asArr().first().asObj()["functionResponse"].asObj()
		assertEquals("class A", fr["response"].asObj().str("result"))
		assertFalse("an id the API never sent must not be invented", "id" in fr)
	}

	@Test fun historySurvivesSwitchingProviders() {
		val foreign = Message(Author.ASSISTANT, "t", listOf(dev.warsha.engine.ai.ToolCall("x1", "read_file", mapOf("path" to "a"))), raw = listOf(mapOf("weird" to 1)), rawProvider = "gemini")
		replies.add(Reply(200, sse("""{"type":"message_stop"}""")))
		AnthropicProvider("K", base).complete(ask(hello, foreign, Message(Author.USER, toolResults = listOf(ToolResult("x1", "read_file", "r")))), CancelToken())
		assertEquals(listOf("text", "tool_use"), hits[0].body["messages"].asArr()[1].asObj()["content"].asArr().map { it.asObj().str("type") })
	}

	@Test fun errorsAreClassified() {
		val p = AnthropicProvider("KEY", base)
		fun fail(r: Reply): AiException { replies.add(r); return expect { p.complete(ask(hello), CancelToken()) } }
		fail(Reply(401, """{"error":{"message":"invalid x-api-key"}}""")).let { assertFalse(it.retryable); assertEquals(401, it.status) }
		fail(Reply(429, """{"error":{"message":"slow down"}}""", mapOf("retry-after" to "7"))).let { assertTrue(it.retryable); assertEquals(7000L, it.retryAfterMs) }
		fail(Reply(529, "")).let { assertTrue(it.retryable) }
		fail(Reply(200, sse("""{"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}"""))).let { assertTrue(it.retryable) }
		fail(Reply(200, sse("""{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""))).let { assertTrue("cut-off stream", it.retryable) }
		expect<IllegalArgumentException> { AnthropicProvider("KEY", "http://example.com") }
	}

	@Test fun cutOffArgumentsAreFlagged() {
		replies.add(Reply(200, sse(
			"""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c","function":{"name":"read_file","arguments":"{\"path\":\"a."}}]}}]}""",
			"""{"choices":[{"delta":{},"finish_reason":"length"}]}""",
		)))
		val r = OpenAiProvider("K", base).complete(ask(hello), CancelToken())
		assertEquals(StopReason.MAX_TOKENS, r.stop)
		assertTrue(r.message.toolCalls.single().malformed)
	}

	@Test fun cancelInterruptsABlockedRead() {
		replies.add(Reply(200, sse("""{"type":"message_stop"}"""), delayMs = 20_000))
		val token = CancelToken()
		Thread { Thread.sleep(400); token.cancel() }.start()
		val t0 = System.nanoTime()
		expect<CancelledException> { AnthropicProvider("K", base).complete(ask(hello), token) }
		assertTrue("took ${(System.nanoTime() - t0) / 1_000_000} ms", System.nanoTime() - t0 < 5_000_000_000)
	}
}
