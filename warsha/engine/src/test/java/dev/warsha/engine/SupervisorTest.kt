package dev.warsha.engine

import dev.warsha.engine.agents.AgentRole
import dev.warsha.engine.agents.IdeHooks
import dev.warsha.engine.agents.ApprovalMode
import dev.warsha.engine.agents.RunConfig
import dev.warsha.engine.agents.RunReport
import dev.warsha.engine.agents.RunState
import dev.warsha.engine.agents.RunStatus
import dev.warsha.engine.agents.RunStore
import dev.warsha.engine.agents.Supervisor
import dev.warsha.engine.agents.TaskStatus
import dev.warsha.engine.agents.VerifyStatus
import dev.warsha.engine.agents.ModelBinding
import dev.warsha.engine.agents.ModelTier
import dev.warsha.engine.ai.AiException
import dev.warsha.engine.ai.AiProvider
import dev.warsha.engine.ai.AiRequest
import dev.warsha.engine.ai.AiResponse
import dev.warsha.engine.ai.Author
import dev.warsha.engine.ai.Message
import dev.warsha.engine.ai.StopReason
import dev.warsha.engine.ai.ToolCall
import dev.warsha.engine.ai.Usage
import dev.warsha.engine.build.BuildExecutor
import dev.warsha.engine.build.GradleRunner
import dev.warsha.engine.build.Toolchain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Stands in for the model with a fixed list of moves per task. Everything else (files, locks, checkpoints,
 * Gradle) is real. The step is derived from the conversation, so it stays correct after a restart.
 */
class ScriptedModel(private val moves: Map<String, List<(AiRequest) -> List<ToolCall>>>, private val delayMs: Long = 0, private val before: () -> Unit = {}) : AiProvider {
	override val id = "scripted"
	val requests = java.util.concurrent.CopyOnWriteArrayList<AiRequest>()
	override fun listModels(cancel: CancelToken) = listOf("scripted")

	override fun complete(request: AiRequest, cancel: CancelToken, onText: (String) -> Unit): AiResponse {
		requests.add(request)
		before()
		repeat((delayMs / 20).toInt()) { cancel.check(); Thread.sleep(20) }
		val first = request.messages.first().text
		val key = moves.keys.firstOrNull { "Your task: $it\n" in first } ?: "plan"
		val step = request.messages.count { it.author == Author.ASSISTANT }
		val calls = moves.getValue(key).getOrElse(step) { error("No move $step for $key; last results: ${request.messages.last().toolResults}") }(request)
		return AiResponse(Message(Author.ASSISTANT, "", calls), Usage(100, 10), if (calls.isEmpty()) StopReason.END else StopReason.TOOL_USE)
	}
}

private val counter = AtomicInteger()
fun call(name: String, vararg args: Pair<String, Any?>): (AiRequest) -> List<ToolCall> = { listOf(ToolCall("c${counter.incrementAndGet()}", name, mapOf(*args))) }
fun done(summary: String = "ok", success: Boolean = true) = call("finish", "summary" to summary, "success" to success)
fun plan(vararg tasks: Map<String, Any?>) = call("submit_plan", "tasks" to tasks.toList())
fun task(id: String, role: AgentRole = AgentRole.DEVELOPER, vararg deps: String) = mapOf("id" to id, "title" to id, "role" to role.name, "instructions" to "do $id", "depends_on" to deps.toList())
fun AiRequest.lastResult() = messages.last().toolResults.last()

class SupervisorTest {
	private val root = tempDir()
	private val runs = tempDir()
	private val store = RunStore(runs)
	private fun file(p: String) = File(root, p)
	private fun config(mode: ApprovalMode = ApprovalMode.AUTO_SAFE, verify: List<String> = emptyList()) = RunConfig("Goal", root.path, true, mode, verify)
	private fun supervisor(m: AiProvider, run: RunState, builder: BuildExecutor? = null, online: () -> Boolean = { true }) =
		Supervisor(store, run, mapOf(ModelTier.STANDARD to ModelBinding(m, "m", 1.0, 5.0)), IdeHooks.of(builder), online, retryBaseMs = 5)

	@Test fun reviewGateHoldsUntilTheUserDecides() {
		file("A.java").writeText("class A {}\n")
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("one"), task("docs", AgentRole.DOCS, "one"))),
			"one" to listOf(
				call("edit_file", "path" to "A.java", "old_text" to "class A {}", "new_text" to "class A { int x; }"),
				call("write_file", "path" to "B.java", "content" to "class B {}\n"),
				done(),
				{ r -> assertTrue(r.lastResult().content, "Rejected: B.java" in r.lastResult().content && "not needed" in r.lastResult().content); done("without B")(r) },
			),
			"docs" to listOf(done("nothing to document")),
		))
		val run = store.create(config(ApprovalMode.REVIEW_ALL))
		assertEquals(RunStatus.WAITING_APPROVAL, supervisor(m, run).execute())
		assertEquals("nothing may touch the disk before approval", "class A {}\n", file("A.java").readText())
		assertEquals(TaskStatus.PENDING, run.task("docs")!!.status)
		assertEquals(0 to 2, run.progress)

		// The app may be killed here; the review happens on a reloaded run.
		val again = store.load(run.id)!!
		val s = supervisor(m, again)
		s.review("one", setOf("A.java"), "not needed")
		assertEquals(RunStatus.COMPLETED, s.execute())
		assertEquals("class A { int x; }\n", file("A.java").readText())
		assertFalse(file("B.java").exists())
		assertEquals(2 to 2, again.progress)
		assertEquals(VerifyStatus.NOT_RUN, again.verify)
		assertTrue("NOT built" in RunReport.markdown(again))
		assertTrue(again.cost!! > 0)
		val log = store.auditLog(run.id).map { it.action }
		for (a in listOf("tool", "propose", "approval-needed", "review", "apply", "finished")) assertTrue("$a in $log", a in log)
	}

	@Test fun approvalDoesNotCoverLaterEdits() {
		file("A.java").writeText("v0")
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("one"))),
			"one" to listOf(
				call("write_file", "path" to "A.java", "content" to "v1"), call("write_file", "path" to "B.java", "content" to "b"), done(),
				call("write_file", "path" to "A.java", "content" to "sneaky"), done(),
			),
		))
		val run = store.create(config(ApprovalMode.REVIEW_ALL))
		val s = supervisor(m, run)
		s.execute()
		s.review("one", setOf("A.java"))
		assertEquals("the changed proposal needs a new review", RunStatus.WAITING_APPROVAL, s.execute())
		assertEquals("v0", file("A.java").readText())
	}

	@Test fun safeModeStillStopsForBuildScripts() {
		file("build.gradle.kts").writeText("plugins {}\n")
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("src"), task("gradle", AgentRole.GRADLE))),
			"src" to listOf(call("write_file", "path" to "src/A.java", "content" to "class A {}"), done()),
			"gradle" to listOf(call("edit_file", "path" to "build.gradle.kts", "old_text" to "plugins {}", "new_text" to "plugins { java }"), done()),
		))
		val run = store.create(config())
		assertEquals(RunStatus.WAITING_APPROVAL, supervisor(m, run).execute())
		assertTrue(file("src/A.java").exists())
		assertEquals("plugins {}\n", file("build.gradle.kts").readText())
		assertEquals(TaskStatus.DONE, run.task("src")!!.status)
	}

	@Test fun rulesAreEnforcedByCodeNotByPrompt() {
		file("K.java").writeText("String apiKey = \"abcd1234efgh\";\nint a;\n")
		file("release.jks").writeText("x")
		fun expectError(part: String, next: (AiRequest) -> List<ToolCall>): (AiRequest) -> List<ToolCall> = { r ->
			assertTrue("expected '$part' in: ${r.lastResult().content}", r.lastResult().isError && part in r.lastResult().content); next(r)
		}
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("x", AgentRole.MANAGER)), expectError("Unknown role", plan(task("a", AgentRole.DEVELOPER, "b"), task("b", AgentRole.DEVELOPER, "a"))),
				expectError("circular", plan(task("sec", AgentRole.SECURITY), task("dev")))),
			"sec" to listOf(call("write_file", "path" to "a.txt", "content" to "x"), expectError("may not use", done("reported"))),
			"dev" to listOf(
				call("read_file", "path" to "release.jks"), expectError("Protected", call("write_file", "path" to "../evil.txt", "content" to "x")),
				expectError("relative", call("read_file", "path" to "K.java")),
				{ r -> assertFalse("abcd1234efgh" in r.lastResult().content); call("write_file", "path" to "K.java", "content" to r.lastResult().content)(r) },
				expectError("redaction mark", call("write_file", "path" to "N.java", "content" to "String token = \"zz99-real-secret\";")),
				expectError("credential", call("run_gradle", "tasks" to listOf("--init-script=/x"))),
				expectError("task names only", call("run_gradle", "tasks" to listOf(":app:publishReleaseBundle"))),
				expectError("for the user to run", call("run_gradle", "tasks" to listOf("clean", "pubRel"))),
				expectError("for the user to run", call("run_gradle", "tasks" to listOf("buildAndUpload"))),
				expectError("for the user to run", call("run_gradle", "tasks" to listOf("assembleDebug"))),
				expectError("not available", done("partial")),
			),
		))
		val run = store.create(config())
		assertEquals(RunStatus.COMPLETED, supervisor(m, run).execute())
		assertFalse(File(root.parentFile, "evil.txt").exists())
		assertFalse(m.requests.any { r -> r.messages.any { x -> x.text.contains("abcd1234efgh") || x.toolResults.any { "abcd1234efgh" in it.content } } })
	}

	@Test fun aRunThatKeepsKillingTheProcessIsNotRestartedForever() {
		val id = store.create(config()).id
		fun afterCrash(progress: Long = 0) = store.load(id)!!.run {
			status = RunStatus.RUNNING
			usage = Usage(usage.input + progress)
			mayRestart().also { store.save(this) }
		}
		assertEquals(listOf(true, true, true, false), List(4) { afterCrash() })
		assertTrue("progress starts the count again", afterCrash(progress = 10))
	}

	@Test fun parallelAgentsCannotEditTheSameFile() {
		file("S.java").writeText("a\nb\n")
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("p1"), task("p2"))),
			"p1" to listOf(call("edit_file", "path" to "S.java", "old_text" to "a", "new_text" to "A"), { r -> Thread.sleep(700); done()(r) }),
			"p2" to listOf({ r -> Thread.sleep(250); call("edit_file", "path" to "S.java", "old_text" to "b", "new_text" to "B")(r) },
				{ r -> assertTrue(r.lastResult().content, "being edited by task 'p1'" in r.lastResult().content); Thread.sleep(900); call("edit_file", "path" to "S.java", "old_text" to "b", "new_text" to "B")(r) }, done()),
		))
		val run = store.create(config())
		// The control center reads the same objects while agents work.
		var readerError: Throwable? = null
		val reader = Thread { try { while (!run.status.terminal) { RunReport.markdown(run); run.toJson(); run.tasks.forEach { it.pendingPaths(); it.pendingChanges(); it.appliedPaths() } } } catch (e: Throwable) { readerError = e } }.apply { start() }
		assertEquals(RunStatus.COMPLETED, supervisor(m, run).execute())
		reader.join(2000)
		assertNull(readerError)
		assertEquals("A\nB\n", file("S.java").readText())
	}

	@Test fun transientErrorsRetryAndPermanentOnesStop() {
		val fails = AtomicInteger(3)
		val m = ScriptedModel(mapOf("plan" to listOf(plan(task("t"))), "t" to listOf(done()))) { if (fails.getAndDecrement() > 0) throw AiException("busy", 529, true) }
		assertEquals(RunStatus.COMPLETED, supervisor(m, store.create(config())).execute())
		val bad = ScriptedModel(emptyMap()) { throw AiException("HTTP 401: invalid key", 401, false) }
		val run = store.create(config())
		assertEquals(RunStatus.FAILED, supervisor(bad, run).execute())
		assertEquals(1, bad.requests.size)
		assertTrue("invalid key" in run.task("plan")!!.error!!)
		assertNull(run.progress)
		val crash = ScriptedModel(emptyMap()) { throw OutOfMemoryError("heap") }
		assertEquals("an Error must not leave the run hanging", RunStatus.FAILED, supervisor(crash, store.create(config())).execute())
		val dead = ScriptedModel(emptyMap()) { throw AiException("down", 503, true) }
		assertEquals(RunStatus.FAILED, supervisor(dead, store.create(config())).execute())
		assertEquals(6, dead.requests.size)
	}

	@Test fun offlineAndBudgetAndConsentStopTheRun() {
		val m = ScriptedModel(mapOf("plan" to listOf(plan(task("a"), task("b", AgentRole.DEVELOPER, "a"))), "a" to listOf(done()), "b" to listOf(done())))
		var online = false
		val run = store.create(config().copy(maxTotalTokens = 200))
		assertEquals(RunStatus.WAITING_NETWORK, supervisor(m, run, online = { online }).execute())
		assertEquals(0, m.requests.size)
		online = true
		assertEquals(RunStatus.BUDGET_EXCEEDED, supervisor(m, run, online = { online }).execute())
		assertEquals(1 to 2, run.progress)
		supervisor(m, run).apply { raiseTokenLimit(10_000); assertEquals(RunStatus.COMPLETED, execute()) }
		expect<IllegalStateException> { supervisor(m, store.create(config().copy(consentToSendFiles = false))).execute() }
	}

	@Test fun pauseKeepsWorkAndCancelEndsIt() {
		val moves = mapOf("plan" to listOf(plan(task("t"))), "t" to listOf(call("write_file", "path" to "P.java", "content" to "class P {}"), done()))
		val run = store.create(config())
		val s = supervisor(ScriptedModel(moves, delayMs = 300), run)
		Thread { while (run.task("t")?.pending?.isNotEmpty() != true) Thread.sleep(5); s.pause() }.start()
		assertEquals(RunStatus.PAUSED, s.execute())
		assertFalse(file("P.java").exists())
		val back = store.load(run.id)!!
		assertTrue("P.java" in back.task("t")!!.pending)
		assertEquals(RunStatus.COMPLETED, supervisor(ScriptedModel(moves), back).execute())
		assertTrue(file("P.java").exists())

		val run2 = store.create(config())
		val s2 = supervisor(ScriptedModel(moves, delayMs = 5000), run2)
		Thread { Thread.sleep(300); s2.cancel() }.start()
		assertEquals(RunStatus.CANCELLED, s2.execute())
		assertEquals(RunStatus.CANCELLED, store.load(run2.id)!!.status)
	}

	/** Kills a separate JVM with SIGKILL in the middle of a run, then continues from disk in this one. */
	@Test fun runSurvivesKillMinusNine() {
		// Built from the classes themselves: java.class.path differs between test launchers.
		val cp = listOf(CrashVictim::class.java, Supervisor::class.java, Unit::class.java, com.android.apksig.ApkSigner::class.java)
			.map { File(it.protectionDomain.codeSource.location.toURI()).path }.distinct().joinToString(File.pathSeparator)
		val p = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp", cp, "dev.warsha.engine.CrashVictim", root.path, runs.path).redirectErrorStream(true).start()
		val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
		while (store.list().firstOrNull()?.task("t2")?.pending?.containsKey("Two.java") != true) {
			assertTrue("victim made no progress: ${if (p.isAlive) "" else p.inputStream.bufferedReader().readText()}", System.nanoTime() < deadline && p.isAlive)
			Thread.sleep(20)
		}
		p.destroyForcibly().waitFor()
		val run = store.interrupted().single()
		assertEquals(TaskStatus.DONE, run.task("t1")!!.status)
		assertFalse(file("Two.java").exists())
		val m = ScriptedModel(CrashVictim.MOVES)
		assertEquals(RunStatus.COMPLETED, supervisor(m, run).execute())
		assertEquals("class Two {}", file("Two.java").readText())
		assertFalse("finished work must not run again", m.requests.any { "Your task: t1" in it.messages.first().text || it.messages.size == 1 && "Your task: t2" in it.messages.first().text })
	}

	// ---- build, repair, rebuild with a real Gradle ----

	private fun gradle(): BuildExecutor {
		val g = System.getenv("PATH").split(File.pathSeparator).map { File(it, "gradle") }.firstOrNull { it.canExecute() }
		assumeTrue("Gradle not on PATH", g != null)
		return GradleRunner(Toolchain(File(System.getProperty("java.home")), gradle = g), maxHeapMb = 512)
	}

	private fun javaProject() {
		file("settings.gradle").writeText("rootProject.name = 'demo'\n")
		file("build.gradle").writeText("plugins { id 'java' }\n")
		file("src/main/java/demo").mkdirs()
		file("src/main/java/demo/Calc.java").writeText("package demo;\n\npublic class Calc {\n    public int add(int a, int b) {\n        return a + c;\n    }\n}\n")
	}

	@Test fun repairLoopRollsBackUselessFixThenSucceeds() {
		javaProject()
		val calc = "src/main/java/demo/Calc.java"
		val useless = call("edit_file", "path" to calc, "old_text" to "public class Calc {", "new_text" to "public final class Calc {")
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("feature"))),
			"feature" to listOf(done("no change")),
			"Repair build (1/4)" to listOf({ r ->
				val t = r.messages.first().text
				assertTrue(t, "cannot find symbol (symbol: variable c" in t && ">5:         return a + c;" in t && root.path !in t)
				useless(r)
			}, done("made the class final")),
			"Repair build (2/4)" to listOf(
				{ r -> assertTrue("made the class final" in r.messages.first().text); useless(r) }, done("same idea again"),
				{ r -> assertTrue(r.lastResult().content, "already tried" in r.lastResult().content); call("edit_file", "path" to calc, "old_text" to "a + c", "new_text" to "a + b")(r) },
				done("fixed the typo"),
			),
		))
		val run = store.create(config(verify = listOf("compileJava")))
		assertEquals(RunReport.markdown(run), RunStatus.COMPLETED, supervisor(m, run, gradle()).execute())
		assertEquals(VerifyStatus.PASSED, run.verify)
		val text = file(calc).readText()
		assertTrue(text, "a + b" in text && "final" !in text)
		assertEquals(listOf(true, false), run.repairs.map { it.rolledBack })
		assertTrue(file("build/classes/java/main/demo/Calc.class").exists())
		assertTrue("rollback" in store.auditLog(run.id).map { it.action })
	}

	@Test fun repairLoopStopsAtItsLimitAndReportsFailure() {
		javaProject()
		val n = AtomicInteger()
		val fix = listOf<(AiRequest) -> List<ToolCall>>(
			{ r -> call("edit_file", "path" to "src/main/java/demo/Calc.java", "old_text" to "package demo;", "new_text" to "package demo; // ${n.incrementAndGet()}")(r) }, done("comment"))
		val m = ScriptedModel(mapOf("plan" to listOf(plan(task("f"))), "f" to listOf(done()), "Repair build (1/2)" to fix, "Repair build (2/2)" to fix))
		val run = store.create(config(verify = listOf("compileJava")).copy(maxRepairAttempts = 2))
		assertEquals(RunStatus.FAILED, supervisor(m, run, gradle()).execute())
		assertEquals(VerifyStatus.FAILED, run.verify)
		assertFalse("//" in file("src/main/java/demo/Calc.java").readText())
		assertTrue(run.note, "2 repair attempts" in run.note)
	}

	@Test fun cancellingStopsGradle() {
		file("settings.gradle").writeText("")
		file("build.gradle").writeText("task slow { doLast { Thread.sleep(60000) } }\n")
		val token = CancelToken()
		Thread { Thread.sleep(4000); token.cancel() }.start()
		val r = gradle().build(dev.warsha.engine.build.BuildRequest(root, listOf("slow")), token) {}
		assertTrue(r.cancelled && !r.success)
		assertTrue("${r.durationMs}", r.durationMs < 15_000)
	}
}

object CrashVictim {
	val MOVES = mapOf(
		"plan" to listOf(plan(task("t1"), task("t2", AgentRole.DEVELOPER, "t1"))),
		"t1" to listOf(call("write_file", "path" to "One.java", "content" to "class One {}"), done()),
		"t2" to listOf(call("write_file", "path" to "Two.java", "content" to "class Two {}"), done()),
	)

	@JvmStatic fun main(args: Array<String>) {
		val store = RunStore(File(args[1]))
		val run = store.create(RunConfig("Goal", args[0], true, ApprovalMode.AUTO_SAFE))
		Supervisor(store, run, mapOf(ModelTier.STANDARD to ModelBinding(ScriptedModel(MOVES, delayMs = 400), "m")), IdeHooks.of(null)).execute()
	}
}
