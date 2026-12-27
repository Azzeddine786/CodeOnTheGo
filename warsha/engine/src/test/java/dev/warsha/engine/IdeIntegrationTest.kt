package dev.warsha.engine

import com.sun.net.httpserver.HttpServer
import dev.warsha.engine.agents.AgentRole
import dev.warsha.engine.agents.AppRun
import dev.warsha.engine.agents.ApprovalMode
import dev.warsha.engine.agents.FileChange
import dev.warsha.engine.agents.IdeHooks
import dev.warsha.engine.agents.ModelBinding
import dev.warsha.engine.agents.ModelTier
import dev.warsha.engine.agents.RunConfig
import dev.warsha.engine.agents.RunState
import dev.warsha.engine.agents.RunStatus
import dev.warsha.engine.agents.RunStore
import dev.warsha.engine.agents.Supervisor
import dev.warsha.engine.agents.TaskStatus
import dev.warsha.engine.agents.VerifyStatus
import dev.warsha.engine.build.AppModule
import dev.warsha.engine.build.BuildExecutor
import dev.warsha.engine.build.BuildGoal
import dev.warsha.engine.build.BuildPlan
import dev.warsha.engine.build.BuildRequest
import dev.warsha.engine.build.BuildResult
import dev.warsha.engine.build.BuildUnavailableException
import dev.warsha.engine.build.GradleRunner
import dev.warsha.engine.build.TestResults
import dev.warsha.engine.build.TestStatus
import dev.warsha.engine.build.Toolchain
import dev.warsha.engine.sdk.SdkRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Behaviour that only matters inside an IDE: open editors, a borrowed build engine, app launches. */
class IdeIntegrationTest {
	private val root = tempDir()
	private val store = RunStore(tempDir())
	private fun file(p: String) = File(root, p)
	private fun config(verify: List<String> = emptyList()) = RunConfig("Goal", root.path, true, ApprovalMode.AUTO_SAFE, verify)
	private fun supervisor(m: ScriptedModel, run: RunState, ide: IdeHooks) = Supervisor(store, run, mapOf(ModelTier.STANDARD to ModelBinding(m, "m")), ide, retryBaseMs = 5)

	private fun moves(vararg steps: (dev.warsha.engine.ai.AiRequest) -> List<dev.warsha.engine.ai.ToolCall>) = ScriptedModel(mapOf("plan" to listOf(plan(task("t"))), "t" to steps.toList()))

	@Test fun unsavedEditorTextIsNeverOverwritten() {
		val f = file("A.java").apply { writeText("old\n") }
		var buffer: String? = null
		val changed = CopyOnWriteArrayList<String>()
		val ide = object : IdeHooks {
			override fun builder(): BuildExecutor? = null
			override fun flush(file: File) { buffer?.takeIf { file == f }?.let { f.writeText(it); buffer = null } }
			override fun changed(file: File, change: FileChange) { changed.add(change.path) }
		}
		val m = moves(
			call("edit_file", "path" to "A.java", "old_text" to "old", "new_text" to "agent"),
			// The user types in the editor after the agent read the file and before its edit is applied.
			{ r -> buffer = "old\nuser typing\n"; done()(r) },
			{ r -> assertTrue(r.lastResult().content, "Changed by someone else" in r.lastResult().content); call("read_file", "path" to "A.java")(r) },
			{ r -> assertTrue("user typing" in r.lastResult().content); call("edit_file", "path" to "A.java", "old_text" to "old", "new_text" to "agent")(r) },
			done(),
		)
		assertEquals(RunStatus.COMPLETED, supervisor(m, store.create(config()), ide).execute())
		assertEquals("agent\nuser typing\n", f.readText())
		assertEquals(listOf("A.java"), changed)
	}

	@Test fun runWaitsForTheProjectToOpenInsteadOfFinishingUnverified() {
		var open = false
		val built = CopyOnWriteArrayList<List<String>>()
		val ide = object : IdeHooks {
			override val canBuildLater = true
			override fun builder(): BuildExecutor? = if (!open) null else BuildExecutor { r, _, _ -> built.add(r.tasks); BuildResult.fromOutput(true, listOf("BUILD SUCCESSFUL"), 1) }
		}
		val m = moves(call("write_file", "path" to "B.java", "content" to "class B {}"), call("run_gradle", "tasks" to listOf(":app:check")), { r -> assertTrue("SUCCESSFUL" in r.lastResult().content); done()(r) })
		val run = store.create(config(listOf(":app:assembleDebug")))
		assertEquals(RunStatus.WAITING_BUILD, supervisor(m, run, ide).execute())
		assertEquals(TaskStatus.WAITING_BUILD, run.task("t")!!.status)
		assertTrue("edits go on without a build", file("B.java").exists())

		open = true
		val again = store.load(run.id)!!
		assertEquals(RunStatus.COMPLETED, supervisor(m, again, ide).execute())
		assertEquals(VerifyStatus.PASSED, again.verify)
		assertEquals(listOf(listOf(":app:check"), listOf(":app:assembleDebug")), built.toList())
	}

	@Test fun projectClosingDuringVerificationIsNotAFailure() {
		var refuse = true
		val ide = object : IdeHooks {
			override val canBuildLater = true
			override fun builder() = BuildExecutor { _, _, _ -> if (refuse) throw BuildUnavailableException("closed") else BuildResult.fromOutput(true, emptyList(), 1) }
		}
		val m = moves(done())
		val run = store.create(config(listOf("x")))
		assertEquals(RunStatus.WAITING_BUILD, supervisor(m, run, ide).execute())
		assertEquals(0, run.repairs.size)
		refuse = false
		assertEquals(RunStatus.COMPLETED, supervisor(m, run, ide).execute())
	}

	@Test fun agentsLaunchTheAppAndReadItsLogRedacted() {
		val ide = object : IdeHooks {
			override fun builder() = BuildExecutor { _, _, _ -> BuildResult.fromOutput(true, emptyList(), 1) }
			override val canRunApp = true
			override fun runApp(cancel: CancelToken) = AppRun(true, "Launched")
			override fun appLog() = "FATAL EXCEPTION: main\njava.lang.NullPointerException\napiKey=\"abcd1234efgh\""
		}
		val m = ScriptedModel(mapOf(
			"plan" to listOf(plan(task("qa", AgentRole.QA), task("ui", AgentRole.UI_UX))),
			"qa" to listOf(call("run_app"), call("read_app_log"), { r -> assertTrue("NullPointerException" in r.lastResult().content && "abcd1234efgh" !in r.lastResult().content); done()(r) }),
			"ui" to listOf(call("run_app"), { r -> assertTrue("may not use" in r.lastResult().content); done()(r) }),
		))
		assertEquals(RunStatus.COMPLETED, supervisor(m, store.create(config()), ide).execute())
		val plain = moves({ r -> assertFalse("not offered where it cannot work", r.tools.any { it.name == "run_app" }); done()(r) })
		assertEquals(RunStatus.COMPLETED, supervisor(plain, store.create(config()), IdeHooks.of(null)).execute())
	}

	@Test fun buildPlanFollowsTheSelectedFlavor() {
		val dir = tempDir()
		val m = AppModule(":apps:shop", dir, listOf("freeDebug", "freeRelease", "proDebug", "proRelease"), "proDebug")
		assertEquals(listOf(":apps:shop:bundleProRelease"), BuildPlan.tasks(BuildGoal.RELEASE_AAB_SIGNED, m))
		assertEquals(listOf("clean", ":apps:shop:assembleProDebug"), BuildPlan.tasks(BuildGoal.DEBUG_APK, m, clean = true))
		assertEquals(listOf(":apps:shop:assembleProDebug", ":apps:shop:testProDebugUnitTest"), BuildPlan.verification(m))
		assertEquals(listOf(":assembleRelease"), BuildPlan.tasks(BuildGoal.RELEASE_APK_UNSIGNED, AppModule(":", dir, listOf("debug", "release"), "debug")))
		expect<IllegalArgumentException> { BuildPlan.tasks(BuildGoal.RELEASE_APK_SIGNED, m.copy(variants = listOf("debug"), selectedVariant = "debug")) }

		for (p in listOf("outputs/apk/pro/release/shop-pro-release-unsigned.apk", "outputs/apk/free/release/shop-free-release.apk", "outputs/apk/androidTest/pro/debug/t.apk", "outputs/bundle/proRelease/shop-pro-release.aab", "outputs/apk/pro/release/output-metadata.json")) File(dir, p).apply { parentFile.mkdirs(); writeText("x") }
		assertEquals(listOf("shop-pro-release-unsigned.apk"), BuildPlan.outputs(BuildGoal.RELEASE_APK_UNSIGNED, m).map { it.name })
		assertEquals(listOf("shop-pro-release.aab"), BuildPlan.outputs(BuildGoal.RELEASE_AAB_SIGNED, m).map { it.name })
		assertEquals(emptyList<File>(), BuildPlan.outputs(BuildGoal.DEBUG_APK, m))
	}

	/** Real Gradle, real TestNG, real XML reports. */
	@Test fun testReportsComeFromARealGradleRun() {
		val gradle = System.getenv("PATH").split(File.pathSeparator).map { File(it, "gradle") }.firstOrNull { it.canExecute() }
		val libs = gradle?.canonicalFile?.parentFile?.parentFile?.let { File(it, "lib") }
		val testng = libs?.walkTopDown()?.firstOrNull { it.name.startsWith("testng-") }
		val jcommander = libs?.walkTopDown()?.firstOrNull { it.name.startsWith("jcommander") }
		val bsh = libs?.walkTopDown()?.firstOrNull { it.name.startsWith("bsh") }
		assumeTrue("This Gradle has no bundled TestNG", testng != null)
		file("settings.gradle").writeText("rootProject.name = 'demo'\n")
		file("build.gradle").writeText("plugins { id 'java' }\ndependencies { testImplementation files(${listOfNotNull(testng, jcommander, bsh).joinToString { "'$it'" }}) }\ntest { useTestNG() }\n")
		file("src/test/java").mkdirs()
		file("src/test/java/SumTest.java").writeText("import org.testng.annotations.Test;\npublic class SumTest {\n  @Test public void good() {}\n  @Test public void bad() { throw new IllegalStateException(\"2+2 was 5\"); }\n  @Test(enabled = false) public void off() {}\n}\n")
		val r = GradleRunner(Toolchain(File(System.getProperty("java.home")), gradle = gradle), 512).build(BuildRequest(root, listOf("test"), offline = true), CancelToken()) {}
		assertFalse(r.success)
		assertTrue(r.diagnostics.toString(), r.errors.any { it.source == "test" && "bad" in it.message })
		val report = TestResults.read(file("build/test-results/test"))
		assertEquals(r.outputTail, 1, report.count(TestStatus.PASSED))
		val bad = report.cases.single { it.status == TestStatus.FAILED }
		assertEquals("SumTest" to "bad", bad.className to bad.name)
		assertTrue("2+2 was 5" in bad.failure!!)
		assertFalse(report.passed)
		assertFalse("no tests is not a pass", TestResults.read(file("nothing")).passed)
	}

	@Test fun sdkPlatformIsVerifiedAndInstalled() {
		val zip = ByteArrayOutputStream().also { o ->
			ZipOutputStream(o).use { z -> for ((n, t) in listOf("android-36/android.jar" to "jar", "android-36/source.properties" to "Pkg.Revision=2\n")) { z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
		}.toByteArray()
		val sha1 = MessageDigest.getInstance("SHA-1").digest(zip).toHex()
		fun pkg(path: String, sum: String, extra: String = "", channel: String = "channel-0") = """<remotePackage path="$path" $extra><revision><major>2</major></revision><display-name>Platform</display-name><uses-license ref="lic"/><channelRef ref="$channel"/><archives><archive><complete><size>${zip.size}</size><checksum type="sha1">$sum</checksum><url>platform.zip</url></complete></archive></archives></remotePackage>"""
		val xml = """<?xml version="1.0"?><sdk:sdk-repository xmlns:sdk="http://schemas.android.com/sdk/android/repo/repository2/03"><license id="lic" type="text">Terms</license><channel id="channel-0">stable</channel><channel id="channel-3">canary</channel>
			${pkg("platforms;android-35", "0".repeat(40))}${pkg("platforms;android-36", sha1)}${pkg("platforms;android-9", sha1, "obsolete=\"true\"")}${pkg("platforms;android-99", sha1, channel = "channel-3")}${pkg("build-tools;36.0.0", sha1)}</sdk:sdk-repository>"""
		val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
			createContext("/") { x -> val b = if (x.requestURI.path.endsWith("zip")) zip else xml.toByteArray(); x.sendResponseHeaders(200, b.size.toLong()); x.responseBody.use { it.write(b) } }
			start()
		}
		try {
			val sdk = tempDir()
			val repo = SdkRepository(sdk, "http://127.0.0.1:${server.address.port}/")
			val c = repo.fetch(CancelToken())
			assertEquals("host tools, previews and obsolete packages are left out", listOf("platforms;android-36", "platforms;android-35"), c.packages.map { it.path })
			assertEquals("Terms", c.licenses["lic"])
			expect<IllegalArgumentException> { repo.install(c.packages[0], false, CancelToken()) }
			expect<IOException> { repo.install(c.packages[1], true, CancelToken()) }
			assertEquals("a damaged download leaves nothing", emptyList<String>(), File(sdk, "platforms").list()!!.toList())
			repo.install(c.packages[0], true, CancelToken())
			assertTrue(File(sdk, "platforms/android-36/android.jar").isFile)
			assertEquals(listOf("platforms;android-36" to "2"), repo.installed().map { it.path to it.revision })
			expect<IllegalArgumentException> { repo.install(c.packages[0], true, CancelToken()) }
		} finally {
			server.stop(0)
		}
	}
}
