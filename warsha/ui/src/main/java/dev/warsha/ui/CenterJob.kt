package dev.warsha.ui

import dev.warsha.engine.CancelToken
import dev.warsha.engine.artifact.ArtifactInfo
import dev.warsha.engine.artifact.ArtifactInspector
import dev.warsha.engine.build.AppModule
import dev.warsha.engine.build.BuildGoal
import dev.warsha.engine.build.BuildPlan
import dev.warsha.engine.build.BuildRequest
import dev.warsha.engine.build.BuildResult
import dev.warsha.engine.build.BuildUnavailableException
import dev.warsha.engine.build.TestReport
import dev.warsha.engine.build.TestResults
import dev.warsha.engine.signing.ArtifactSigner
import dev.warsha.engine.signing.SigningKey
import java.io.File

/**
 * A build or test run started from the build or testing center. It lives outside the screen, so leaving the screen
 * neither stops it nor loses its result. The IDE allows one Gradle build at a time, and so does this.
 *
 * @property goal null for a unit test run.
 */
class CenterJob private constructor(val project: File, val module: AppModule, val goal: BuildGoal?) {
	val cancel = CancelToken()
	private val started = System.nanoTime()
	private val tail = ArrayDeque<String>()
	@Volatile private var ended = 0L
	@Volatile var result: BuildResult? = null
		private set
	@Volatile var artifacts: List<ArtifactInfo> = emptyList()
		private set
	@Volatile var tests: TestReport? = null
		private set
	@Volatile var error: Throwable? = null
		private set

	val running get() = ended == 0L
	val seconds get() = ((if (running) System.nanoTime() else ended) - started) / 1_000_000_000

	fun lastLines(n: Int): String = synchronized(tail) { ArrayList(tail) }.takeLast(n).joinToString("\n")

	private fun line(s: String) = synchronized(tail) { tail.addLast(s); if (tail.size > 200) tail.removeFirst() }

	private fun execute(clean: Boolean, key: SigningKey?) {
		try {
			val builder = Warsha.host.hooks(project).builder() ?: throw BuildUnavailableException("The project is not open in the editor")
			// Reports of an earlier run would pass for this one if compilation failed before any test started.
			if (goal == null) BuildPlan.testReports(module).deleteRecursively()
			val tasks = if (goal == null) listOf(BuildPlan.unitTestTask(module)) else BuildPlan.tasks(goal, module, clean)
			val r = builder.build(BuildRequest(project, tasks), cancel, ::line)
			if (goal == null) tests = TestResults.read(BuildPlan.testReports(module))
			else if (r.success) artifacts = BuildPlan.outputs(goal, module).map { ArtifactInspector.inspect(if (key == null) it else sign(it, key)) }
			result = r
		} catch (e: Throwable) {
			error = e
		} finally {
			ended = System.nanoTime()
		}
	}

	/** Next to Gradle's own output, under a name that cannot be mistaken for it. */
	private fun sign(f: File, key: SigningKey): File {
		val out = File(module.buildDir, "outputs/warsha/${f.nameWithoutExtension.removeSuffix("-unsigned")}-signed.${f.extension}")
		out.parentFile?.mkdirs()
		out.delete()
		ArtifactSigner.sign(f, out, key, "warsha")
		return out
	}

	companion object {
		@Volatile var current: CenterJob? = null
			private set

		@Synchronized
		fun start(project: File, module: AppModule, goal: BuildGoal?, clean: Boolean = false, key: SigningKey? = null): CenterJob {
			current?.takeIf { it.running }?.let { return it }
			return CenterJob(project, module, goal).also { j -> current = j; Warsha.io.execute { j.execute(clean, key) } }
		}
	}
}
