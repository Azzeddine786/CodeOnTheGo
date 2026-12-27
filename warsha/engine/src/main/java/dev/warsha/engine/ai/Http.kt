package dev.warsha.engine.ai

import dev.warsha.engine.CancelToken
import dev.warsha.engine.CancelledException
import dev.warsha.engine.json.Json
import dev.warsha.engine.json.asObj
import dev.warsha.engine.json.str
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/** Small HTTPS client for JSON and server-sent events. HttpURLConnection exists on both Android and the JVM. */
internal class Http(baseUrl: String, private val headers: Map<String, String>) {
	private val base = baseUrl.trimEnd('/')

	init {
		val u = URL(base)
		val loopback = u.host in setOf("localhost", "127.0.0.1", "[::1]")
		// Keys must not travel in clear text; plain http is accepted only for a model running on this device.
		require(u.protocol == "https" || (u.protocol == "http" && loopback)) { "The provider address must use https" }
	}

	fun get(path: String, cancel: CancelToken): Any? = call(path, null, cancel) { c -> Json.parse(c.inputStream.bufferedReader().readText()) }

	fun stream(path: String, body: Any?, cancel: CancelToken, onData: (Map<String, Any?>) -> Unit) {
		call(path, body, cancel) { c ->
			val data = StringBuilder()
			fun flush() {
				val text = data.toString()
				data.setLength(0)
				if (text.isEmpty() || text == "[DONE]") return
				onData(try { Json.parse(text).asObj() } catch (e: Json.ParseException) { throw AiException("Malformed stream event", retryable = true, cause = e) })
			}
			c.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
				for (line in lines) {
					cancel.check()
					if (line.isEmpty()) flush()
					else if (line.startsWith("data:")) { if (data.isNotEmpty()) data.append('\n'); data.append(line.substring(5).removePrefix(" ")) }
				}
			}
			flush()
		}
	}

	/**
	 * The transfer runs on its own thread. On some platforms disconnect() waits for a blocked read, so cancelling
	 * must not depend on it: the caller returns at once and the abandoned thread ends when the socket closes.
	 */
	private fun <T> call(path: String, body: Any?, cancel: CancelToken, read: (HttpURLConnection) -> T): T {
		cancel.check()
		val c = URL(base + path).openConnection() as HttpURLConnection
		val job = FutureTask { transfer(c, body, cancel, read) }
		Thread(job, "warsha-http").apply { isDaemon = true }.start()
		val wake = CountDownLatch(1)
		Thread({ runCatching { job.get() }; wake.countDown() }, "warsha-http-wait").apply { isDaemon = true }.start()
		return cancel.whileArmed({ wake.countDown() }) {
			wake.await()
			if (!job.isDone) {
				Thread({ c.disconnect() }, "warsha-http-close").apply { isDaemon = true }.start()
				throw CancelledException()
			}
			try { job.get() } catch (e: ExecutionException) { throw e.cause ?: e }
		}
	}

	private fun <T> transfer(c: HttpURLConnection, body: Any?, cancel: CancelToken, read: (HttpURLConnection) -> T): T {
		try {
			c.connectTimeout = 20_000
			c.readTimeout = 180_000
			c.instanceFollowRedirects = false
			headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
			if (body != null) {
				val bytes = Json.write(body).toByteArray(Charsets.UTF_8)
				c.requestMethod = "POST"
				c.doOutput = true
				c.setRequestProperty("Content-Type", "application/json")
				c.setFixedLengthStreamingMode(bytes.size)
				c.outputStream.use { it.write(bytes) }
			}
			val code = c.responseCode
			if (code !in 200..299) throw failure(code, c)
			return read(c)
		} catch (e: IOException) {
			if (cancel.isCancelled) throw CancelledException()
			throw AiException("Network error: ${e.message ?: e.javaClass.simpleName}", retryable = true, cause = e)
		} finally {
			c.disconnect()
		}
	}

	private fun failure(code: Int, c: HttpURLConnection): AiException {
		val text = runCatching { c.errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
		val detail = runCatching {
			val e = Json.parse(text).asObj()["error"]
			e.asObj().str("message") ?: e as? String
		}.getOrNull() ?: text.take(200)
		val retryAfter = c.getHeaderField("retry-after")?.toDoubleOrNull()?.let { (it * 1000).toLong() }
		val retryable = code == 408 || code == 409 || code == 429 || code >= 500
		return AiException("HTTP $code: ${detail.ifBlank { "no details" }}", code, retryable, retryAfter)
	}
}
