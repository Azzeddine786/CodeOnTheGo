package dev.warsha.engine.json

/**
 * Minimal JSON codec so the engine has no runtime dependency beyond the Kotlin stdlib and behaves the
 * same on a JVM and on Android. Values are Map<String, Any?>, List<Any?>, String, Long, Double,
 * Boolean and null.
 */
object Json {
	class ParseException(message: String) : IllegalArgumentException(message)

	fun parse(text: String): Any? {
		val p = Parser(text)
		val v = p.value(0)
		p.ws()
		if (p.i != text.length) p.fail("trailing characters")
		return v
	}

	fun write(value: Any?): String = StringBuilder().also { emit(it, value) }.toString()

	private fun emit(sb: StringBuilder, v: Any?) {
		when (v) {
			null -> sb.append("null")
			is Boolean -> sb.append(v)
			is Double -> if (v.isNaN() || v.isInfinite()) sb.append("null") else sb.append(v)
			is Float -> emit(sb, v.toDouble())
			is Number -> sb.append(v.toLong())
			is Map<*, *> -> {
				sb.append('{')
				var first = true
				for ((k, x) in v) {
					if (!first) sb.append(',')
					first = false
					string(sb, k.toString()); sb.append(':'); emit(sb, x)
				}
				sb.append('}')
			}
			is Iterable<*> -> {
				sb.append('[')
				var first = true
				for (x in v) {
					if (!first) sb.append(',')
					first = false
					emit(sb, x)
				}
				sb.append(']')
			}
			is Enum<*> -> string(sb, v.name)
			else -> string(sb, v.toString())
		}
	}

	private fun string(sb: StringBuilder, s: String) {
		sb.append('"')
		for (c in s) when (c) {
			'"' -> sb.append("\\\"")
			'\\' -> sb.append("\\\\")
			'\n' -> sb.append("\\n")
			'\r' -> sb.append("\\r")
			'\t' -> sb.append("\\t")
			else -> if (c < ' ' || c == '\u2028' || c == '\u2029') {
				sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
			} else sb.append(c)
		}
		sb.append('"')
	}

	private class Parser(val s: String) {
		var i = 0

		fun fail(why: String): Nothing = throw ParseException("JSON: $why at offset $i")

		fun ws() {
			while (i < s.length && (s[i] == ' ' || s[i] == '\n' || s[i] == '\r' || s[i] == '\t')) i++
		}

		fun value(depth: Int): Any? {
			if (depth > 256) fail("nesting too deep")
			ws()
			if (i >= s.length) fail("unexpected end")
			return when (s[i]) {
				'{' -> obj(depth)
				'[' -> arr(depth)
				'"' -> str()
				't' -> lit("true", true)
				'f' -> lit("false", false)
				'n' -> lit("null", null)
				else -> num()
			}
		}

		private fun <T> lit(word: String, v: T): T {
			if (!s.startsWith(word, i)) fail("invalid literal")
			i += word.length
			return v
		}

		private fun obj(depth: Int): Map<String, Any?> {
			val out = LinkedHashMap<String, Any?>()
			i++
			ws()
			if (i < s.length && s[i] == '}') { i++; return out }
			while (true) {
				ws()
				if (i >= s.length || s[i] != '"') fail("expected key")
				val k = str()
				ws()
				if (i >= s.length || s[i] != ':') fail("expected ':'")
				i++
				out[k] = value(depth + 1)
				ws()
				if (i >= s.length) fail("unterminated object")
				when (s[i++]) {
					',' -> {}
					'}' -> return out
					else -> { i--; fail("expected ',' or '}'") }
				}
			}
		}

		private fun arr(depth: Int): List<Any?> {
			val out = ArrayList<Any?>()
			i++
			ws()
			if (i < s.length && s[i] == ']') { i++; return out }
			while (true) {
				out.add(value(depth + 1))
				ws()
				if (i >= s.length) fail("unterminated array")
				when (s[i++]) {
					',' -> {}
					']' -> return out
					else -> { i--; fail("expected ',' or ']'") }
				}
			}
		}

		private fun str(): String {
			i++
			val sb = StringBuilder()
			while (true) {
				if (i >= s.length) fail("unterminated string")
				when (val c = s[i++]) {
					'"' -> return sb.toString()
					'\\' -> {
						if (i >= s.length) fail("bad escape")
						when (val e = s[i++]) {
							'"', '\\', '/' -> sb.append(e)
							'n' -> sb.append('\n')
							'r' -> sb.append('\r')
							't' -> sb.append('\t')
							'b' -> sb.append('\b')
							'f' -> sb.append('\u000c')
							'u' -> {
								if (i + 4 > s.length) fail("bad unicode escape")
								sb.append((s.substring(i, i + 4).toIntOrNull(16) ?: fail("bad unicode escape")).toChar())
								i += 4
							}
							else -> fail("bad escape")
						}
					}
					else -> sb.append(c)
				}
			}
		}

		private fun num(): Any {
			val start = i
			while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
			val t = s.substring(start, i)
			return t.toLongOrNull() ?: t.toDoubleOrNull() ?: run { i = start; fail("unexpected character") }
		}
	}
}

@Suppress("UNCHECKED_CAST")
fun Any?.asObj(): Map<String, Any?> = this as? Map<String, Any?> ?: emptyMap()

@Suppress("UNCHECKED_CAST")
fun Any?.asArr(): List<Any?> = this as? List<Any?> ?: emptyList()

fun Map<String, Any?>.str(key: String): String? = this[key] as? String
fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()
fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean
