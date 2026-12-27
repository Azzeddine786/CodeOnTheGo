package dev.warsha.engine.build

import dev.warsha.engine.CancelToken
import java.io.File
import java.util.concurrent.TimeUnit

data class BuildRequest(
	val projectDir: File,
	val tasks: List<String>,
	val offline: Boolean = false,
	val timeoutMs: Long = 45 * 60_000L,
)

data class BuildResult(
	val success: Boolean,
	val exitCode: Int,
	val durationMs: Long,
	val diagnostics: List<Diagnostic>,
	val outputTail: String,
	val cancelled: Boolean = false,
	val timedOut: Boolean = false,
) {
	val errors get() = diagnostics.filter { it.severity == Severity.ERROR }

	companion object {
		/** For a build another component ran; only its output lines and outcome are known. */
		fun fromOutput(success: Boolean, lines: List<String>, durationMs: Long, cancelled: Boolean = false, timedOut: Boolean = false): BuildResult {
			val text = lines.joinToString("\n")
			return BuildResult(success && !cancelled && !timedOut, if (success) 0 else 1, durationMs, BuildDiagnostics.parse(text), text, cancelled, timedOut)
		}
	}
}

/** The build could not start, which says nothing about the project: closed editor, or another build in the way. */
class BuildUnavailableException(message: String) : RuntimeException(message)

fun interface BuildExecutor {
	fun build(request: BuildRequest, cancel: CancelToken, onLine: (String) -> Unit): BuildResult
}

/** Runs the project's own wrapper, or the configured Gradle when the project has none. */
class GradleRunner(private val toolchain: Toolchain, private val maxHeapMb: Int = 1536) : BuildExecutor {
	override fun build(request: BuildRequest, cancel: CancelToken, onLine: (String) -> Unit): BuildResult {
		require(request.tasks.isNotEmpty()) { "No Gradle task given" }
		request.tasks.forEach { require(TASK_NAME.matches(it)) { "Not a Gradle task name: $it" } }
		val started = System.nanoTime()
		val process = ProcessBuilder(command(request)).directory(request.projectDir).redirectErrorStream(true).apply {
			environment().apply {
				putAll(toolchain.environment)
				put("JAVA_HOME", toolchain.javaHome.path)
				toolchain.androidSdk?.let { put("ANDROID_HOME", it.path) }
			}
		}.start()
		process.outputStream.close()

		val tail = ArrayDeque<String>()
		val reader = Thread({
			runCatching {
				process.inputStream.bufferedReader().forEachLine { line ->
					synchronized(tail) { tail.addLast(line); if (tail.size > TAIL_LINES) tail.removeFirst() }
					onLine(line)
				}
			}
		}, "gradle-output").apply { isDaemon = true; start() }

		val deadline = started + TimeUnit.MILLISECONDS.toNanos(request.timeoutMs)
		var cancelled = false
		var timedOut = false
		while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
			if (cancel.isCancelled) cancelled = true else if (System.nanoTime() > deadline) timedOut = true else continue
			process.destroy()
			if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly()
			break
		}
		reader.join(5_000)
		val code = if (process.waitFor(5, TimeUnit.SECONDS)) process.exitValue() else -1
		val text = synchronized(tail) { tail.joinToString("\n") }
		return BuildResult(
			code == 0 && !cancelled && !timedOut, code, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
			BuildDiagnostics.parse(text), text, cancelled, timedOut,
		)
	}

	private fun command(r: BuildRequest): List<String> {
		val wrapper = File(r.projectDir, "gradlew")
		val launcher = when {
			// Shared storage is mounted noexec, so the wrapper script goes through sh.
			wrapper.isFile && File(r.projectDir, "gradle/wrapper/gradle-wrapper.jar").isFile -> listOf("sh", wrapper.path)
			toolchain.gradle != null -> listOf(toolchain.gradle.path)
			else -> throw IllegalStateException("The project has no Gradle wrapper and no Gradle is configured")
		}
		return launcher + r.tasks + buildList {
			add("--console=plain")
			add("-Dorg.gradle.jvmargs=-Xmx${maxHeapMb}m -Dfile.encoding=UTF-8")
			if (r.offline) add("--offline")
			toolchain.aapt2?.let { add("-Pandroid.aapt2FromMavenOverride=${it.path}") }
		}
	}

	companion object {
		/** No leading '-', so a task name can never smuggle in a Gradle option such as --init-script. */
		val TASK_NAME = Regex(":?[A-Za-z][A-Za-z0-9_.-]*(:[A-Za-z][A-Za-z0-9_.-]*)*")
		private const val TAIL_LINES = 4000
	}
}
