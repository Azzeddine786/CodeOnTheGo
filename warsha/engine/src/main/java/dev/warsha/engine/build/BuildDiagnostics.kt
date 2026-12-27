package dev.warsha.engine.build

import dev.warsha.engine.sha256

enum class Severity { ERROR, WARNING }

data class Diagnostic(
	val severity: Severity,
	val source: String,
	val message: String,
	val file: String? = null,
	val line: Int? = null,
	val column: Int? = null,
) {
	override fun toString() = buildString {
		append(severity).append(" [").append(source).append("] ")
		if (file != null) { append(file); line?.let { append(':').append(it) }; column?.let { append(':').append(it) }; append(": ") }
		append(message)
	}
}

/** Turns Gradle, javac, kotlinc, AAPT2 and manifest-merger output into structured problems. */
object BuildDiagnostics {
	private val KOTLIN_K2 = Regex("^([ew]): (?:file://)?(/.+?\\.kts?):(\\d+):(\\d+):? (.+)$")
	private val KOTLIN_K1 = Regex("^([ew]): (/.+?\\.kts?): \\((\\d+), (\\d+)\\): (.+)$")
	private val JAVAC = Regex("^(/.+?\\.java):(\\d+): (error|warning): (.+)$")
	private val MERGER = Regex("^\\s*(/[^:]*AndroidManifest\\.xml):(\\d+):(\\d+)(?:-\\d+(?::\\d+)?)? (Error|Warning):\\s*(.*)$")
	private val AAPT = Regex("^(?:ERROR: ?|e: )?(/.+?\\.(?:xml|png|webp|9\\.png|arsc)):(\\d+)(?::(\\d+))?: (?:AAPT: )?error: (.+)$")
	private val AAPT_BARE = Regex("^(?:ERROR: |AAPT: )?(?:AAPT: )?error: (resource .+|failed linking .+)$")
	private val TEST = Regex("^(\\S.+?) > (.+?)(?:\\(\\))? FAILED$")
	private val RESOLVE = Regex("Could not (?:resolve|find) ([\\w.-]+:[\\w.-]+(?::[\\w.+-]+)?)")
	private val ENVIRONMENT = listOf(
		"sdk" to Regex("SDK location not found.*"),
		"sdk" to Regex("Failed to find (?:target with hash string|Build Tools revision|Platform SDK).*"),
		"sdk" to Regex("Failed to install the following Android SDK packages.*"),
		"sdk" to Regex("NDK (?:not configured|at .* did not have).*"),
		"gradle-version" to Regex("Minimum supported Gradle version is .*"),
		"jdk" to Regex("Android Gradle plugin requires Java \\d+ to run.*"),
		"jdk" to Regex(".*Unsupported class file major version \\d+.*"),
		"memory" to Regex(".*(?:java\\.lang\\.OutOfMemoryError|Expiring Daemon because JVM heap space is exhausted).*"),
		"disk" to Regex(".*No space left on device.*"),
		"aapt2" to Regex(".*AAPT2 .*Daemon.*(?:startup failed|shutdown).*"),
		"exec" to Regex(".*(?:Cannot run program|error=13, Permission denied|error=8, Exec format error).*"),
	)

	fun parse(output: String): List<Diagnostic> {
		val out = LinkedHashSet<Diagnostic>()
		val lines = output.lines()
		var i = 0
		while (i < lines.size) {
			val l = lines[i].trimEnd()
			val hit = kotlin(l) ?: javac(lines, i) ?: merger(lines, i) ?: aapt(l) ?: test(l) ?: environment(l.trim())
			if (hit != null) out.add(hit)
			RESOLVE.find(l)?.let { out.add(Diagnostic(Severity.ERROR, "dependency", "Could not resolve ${it.groupValues[1]}")) }
			i++
		}
		if (out.none { it.severity == Severity.ERROR }) whatWentWrong(lines)?.let { out.add(Diagnostic(Severity.ERROR, "gradle", it)) }
		return out.toList()
	}

	/** Stable across line shifts and paths: equal fingerprints mean a fix did not change the failure. */
	fun fingerprint(diagnostics: List<Diagnostic>): String = sha256(
		diagnostics.filter { it.severity == Severity.ERROR }
			.map { "${it.source}|${it.file?.substringAfterLast('/')}|${it.message.replace(Regex("\\d+"), "#")}" }
			.sorted().distinct().joinToString("\n"),
	).take(16)

	fun whatWentWrong(lines: List<String>): String? {
		val start = lines.indexOfFirst { it.startsWith("* What went wrong:") }
		if (start < 0) return null
		return lines.drop(start + 1).takeWhile { !it.startsWith("* Try") && !it.startsWith("* Exception") }
			.joinToString("\n") { it.trim() }.trim().ifEmpty { null }
	}

	private fun kotlin(l: String): Diagnostic? = (KOTLIN_K2.find(l) ?: KOTLIN_K1.find(l))?.destructured?.let { (s, f, ln, col, m) ->
		Diagnostic(if (s == "e") Severity.ERROR else Severity.WARNING, "kotlinc", m, f, ln.toInt(), col.toInt())
	}

	private fun javac(lines: List<String>, i: Int): Diagnostic? = JAVAC.find(lines[i].trimEnd())?.destructured?.let { (f, ln, s, m) ->
		// "cannot find symbol" is useless without the symbol/location lines javac prints a little later.
		val extra = lines.drop(i + 1).take(5).takeWhile { !JAVAC.containsMatchIn(it) }
			.map { it.trim() }.filter { it.startsWith("symbol:") || it.startsWith("location:") }
			.joinToString("; ") { it.replace(Regex("\\s+"), " ") }
		val col = lines.getOrNull(i + 2)?.let { c -> if (c.trim() == "^") c.indexOf('^') + 1 else null }
		Diagnostic(if (s == "error") Severity.ERROR else Severity.WARNING, "javac", if (extra.isEmpty()) m else "$m ($extra)", f, ln.toInt(), col)
	}

	private fun merger(lines: List<String>, i: Int): Diagnostic? = MERGER.find(lines[i].trimEnd())?.destructured?.let { (f, ln, col, s, m) ->
		val text = m.ifBlank { lines.getOrNull(i + 1)?.trim().orEmpty() }
		Diagnostic(if (s == "Error") Severity.ERROR else Severity.WARNING, "manifest", text, f, ln.toInt(), col.toInt())
	}

	private fun aapt(l: String): Diagnostic? = AAPT.find(l)?.destructured?.let { (f, ln, col, m) ->
		Diagnostic(Severity.ERROR, "aapt2", m, f, ln.toInt(), col.toIntOrNull())
	} ?: AAPT_BARE.find(l)?.let { Diagnostic(Severity.ERROR, "aapt2", it.groupValues[1]) }

	private fun test(l: String): Diagnostic? = TEST.find(l)?.destructured?.let { (cls, name) ->
		Diagnostic(Severity.ERROR, "test", "$cls.$name failed")
	}

	private fun environment(l: String): Diagnostic? {
		val text = l.removePrefix("> ").trim()
		return ENVIRONMENT.firstOrNull { it.second.matches(text) }?.let { Diagnostic(Severity.ERROR, it.first, text) }
	}
}
