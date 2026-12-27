package dev.warsha.engine

import dev.warsha.engine.agents.ApplyResult
import dev.warsha.engine.agents.FileChange
import dev.warsha.engine.agents.SecretScanner
import dev.warsha.engine.agents.UnifiedDiff
import dev.warsha.engine.agents.Workspace
import dev.warsha.engine.agents.WorkspaceException
import dev.warsha.engine.build.BuildDiagnostics
import dev.warsha.engine.build.Severity
import dev.warsha.engine.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Random

inline fun <reified T : Throwable> expect(block: () -> Unit): T {
	try { block() } catch (e: Throwable) { if (e is T) return e; throw e }
	throw AssertionError("expected ${T::class.java.simpleName}")
}

fun tempDir(): File = Files.createTempDirectory("warsha").toFile().canonicalFile.also { d -> Runtime.getRuntime().addShutdownHook(Thread { d.deleteRecursively() }) }

class CoreTest {
	@Test fun jsonRoundTrip() {
		val v = mapOf("a" to listOf(1L, 2.5, true, null), "s" to "سطر\n\"quoted\" \\ \u2028 \u0001", "o" to mapOf<String, Any?>())
		assertEquals(v, Json.parse(Json.write(v)))
		assertEquals("é😀", Json.parse("\"\\u00e9\\ud83d\\ude00\""))
		for (bad in listOf("", "{", "[1,]", "{\"a\":1} x", "\"abc", "{a:1}", "tru", "[".repeat(1000))) expect<Json.ParseException> { Json.parse(bad) }
	}

	/** The `patch` program is the referee: whatever the diff says must turn one version into the other. */
	@Test fun diffIsAcceptedByPatch() {
		assumeTrue("patch not installed", File("/usr/bin/patch").canExecute())
		val dir = tempDir()
		File(dir, "keep").writeText("patch -E also removes folders it empties")
		val rnd = Random(7)
		repeat(120) { n ->
			val before = List(rnd.nextInt(60)) { "line ${rnd.nextInt(12)}" }
			val after = before.toMutableList()
			repeat(rnd.nextInt(8)) {
				when (rnd.nextInt(3)) {
					0 -> after.add(rnd.nextInt(after.size + 1), "new ${rnd.nextInt(5)}")
					1 -> if (after.isNotEmpty()) after.removeAt(rnd.nextInt(after.size))
					else -> if (after.isNotEmpty()) after[rnd.nextInt(after.size)] = "changed ${rnd.nextInt(5)}"
				}
			}
			fun text(l: List<String>) = if (l.isEmpty()) "" else l.joinToString("\n") + if (rnd.nextBoolean()) "\n" else ""
			val a = text(before)
			val b = text(after)
			val diff = UnifiedDiff.render("f.txt", a, b)
			if (a == b) { assertEquals("", diff); return@repeat }
			val f = File(dir, "f.txt").apply { writeText(a) }
			val p = ProcessBuilder("patch", "-s", "-E", f.path).redirectErrorStream(true).start()
			p.outputStream.use { it.write(diff.toByteArray()) }
			val out = p.inputStream.bufferedReader().readText()
			assertEquals("patch #$n: $out\n$diff", 0, p.waitFor())
			assertEquals("content #$n", b, if (f.exists()) f.readText() else "")
		}
	}

	@Test fun workspaceStaysInsideTheProject() {
		val outside = tempDir().apply { File(this, "secret.txt").writeText("x") }
		val root = tempDir()
		File(root, "src").mkdirs()
		File(root, "src/A.kt").writeText("class A\n")
		File(root, "release.jks").writeText("k")
		File(root, "local.properties").writeText("sdk.dir=/x")
		Files.createSymbolicLink(File(root, "link").toPath(), outside.toPath())
		val w = Workspace(root)
		for (bad in listOf("../secret.txt", "/etc/passwd", "src/../../secret.txt", "link/secret.txt", "release.jks", "local.properties", ".git/config", "app/upload.keystore", "src//A.kt", "")) {
			expect<WorkspaceException> { w.read(bad) }
			expect<WorkspaceException> { w.apply(FileChange(bad, null, "x")) }
		}
		assertEquals(listOf("src/A.kt"), w.files().toList())
		File(root, "latin.txt").writeBytes(byteArrayOf(0x63, 0xE9.toByte(), 0x0A))
		expect<WorkspaceException> { w.read("latin.txt") }
	}

	@Test fun applyDetectsConflictsAndIsRepeatable() {
		val root = tempDir()
		val f = File(root, "a.txt").apply { writeText("one") }
		val w = Workspace(root)
		val c = FileChange("a.txt", "one", "two")
		assertEquals(ApplyResult.APPLIED, w.apply(c))
		assertEquals(ApplyResult.ALREADY_APPLIED, w.apply(c))
		f.writeText("edited by hand")
		assertEquals(ApplyResult.CONFLICT, w.apply(c))
		assertEquals(ApplyResult.CONFLICT, w.revert(c))
		assertEquals("edited by hand", f.readText())
		assertTrue(FileChange("app/build.gradle.kts", "a", "b").sensitive)
		assertTrue(FileChange("app/src/main/AndroidManifest.xml", "a", "b").sensitive)
		assertTrue(FileChange("a.txt", "a", null).sensitive)
		assertFalse(FileChange("app/src/main/java/A.java", "a", "b").sensitive)
	}

	@Test fun secretsAreFoundAndHidden() {
		val key = "AIza" + "B".repeat(35)
		val text = "val k = \"$key\"\nstorePassword \"hunter22\"\npassword = System.getenv(\"PW\")\nconst val F = \"user_password\"\n{\"api_key\": \"a1b2c3d4\"}"
		assertEquals(setOf("google-api-key", "hardcoded-credential"), SecretScanner.scan(text).map { it.type }.toSet())
		assertEquals(listOf(1, 2, 5), SecretScanner.scan(text).map { it.line })
		assertEquals(1, SecretScanner.scan("storePassword \"azertyuiop\"").size)
		assertEquals(0, SecretScanner.scan("val token = \"Bearer\"\nandroid:inputType=\"textPassword\"\nandroid:id=\"@+id/password_field\"").size)
		val r = SecretScanner.redact(text)
		for (s in listOf(key, "hunter22", "a1b2c3d4")) assertFalse(s, s in r)
		assertTrue("getenv" in r)
		assertEquals(r, SecretScanner.redact(r))
	}

	@Test fun diagnosticsFromRealToolFormats() {
		val out = """
			e: file:///p/app/src/main/java/x/Main.kt:12:5 Unresolved reference 'foo'.
			e: /p/app/src/main/java/x/Old.kt: (3, 9): Type mismatch
			w: file:///p/app/src/main/java/x/Main.kt:20:1 Variable is never used
			/p/app/src/main/java/x/A.java:7: error: cannot find symbol
					lable.setText("x");
					^
			  symbol:   variable lable
			  location: class A
			/p/app/src/main/res/layout/main.xml:10: error: attribute layout_widht not found.
			/p/app/src/main/AndroidManifest.xml:22:9-24:20 Error:
				android:exported needs to be explicitly specified for element <activity#x.Main>.
			CalculatorTest > addition() FAILED
			> Could not resolve com.example:missing:1.0.
			SDK location not found. Define a valid SDK location with an ANDROID_HOME environment variable
		""".trimIndent()
		val d = BuildDiagnostics.parse(out)
		assertEquals(setOf("kotlinc", "javac", "aapt2", "manifest", "test", "dependency", "sdk"), d.map { it.source }.toSet())
		assertEquals(1, d.count { it.severity == Severity.WARNING })
		val javac = d.first { it.source == "javac" }
		assertEquals(7, javac.line)
		assertTrue(javac.message, "variable lable" in javac.message)
		assertTrue(d.first { it.source == "manifest" }.message.startsWith("android:exported"))
		val shifted = BuildDiagnostics.parse(out.replace("Main.kt:12:5", "Main.kt:99:5").replace("/p/", "/q/"))
		assertEquals(BuildDiagnostics.fingerprint(d), BuildDiagnostics.fingerprint(shifted))
		val other = BuildDiagnostics.parse("\n* What went wrong:\nExecution failed for task ':app:x'.\n> Boom\n\n* Try:\n> Run with --info")
		assertEquals("Execution failed for task ':app:x'.\n> Boom", other.single().message)
	}
}
