package dev.warsha.engine

import dev.warsha.engine.project.ProjectImporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ProjectImporterTest {
	private fun zip(vararg e: Pair<String, String>) = ByteArrayInputStream(ByteArrayOutputStream().also { o ->
		ZipOutputStream(o).use { z -> e.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
	}.toByteArray())

	@Test fun addressesPeopleActuallyPaste() {
		val want = "AndroidIDE" to "https://github.com/AndroidIDEOfficial/AndroidIDE/archive/HEAD.zip"
		for (s in listOf("https://github.com/AndroidIDEOfficial/AndroidIDE", "github.com/AndroidIDEOfficial/AndroidIDE.git", " https://github.com/AndroidIDEOfficial/AndroidIDE/ ", "AndroidIDEOfficial/AndroidIDE")) {
			assertEquals(s, want, ProjectImporter.githubArchiveUrl(s))
		}
		assertEquals("https://github.com/a/b/archive/feature/x.zip", ProjectImporter.githubArchiveUrl("https://github.com/a/b/tree/feature/x").second)
		for (s in listOf("", "hello", "https://gitlab.com/a/b", "https://github.com/a")) expect<IllegalArgumentException> { ProjectImporter.githubArchiveUrl(s) }
	}

	@Test fun unpacksAndDescribesAProject() {
		val target = File(tempDir(), "Demo")
		ProjectImporter.unzip(zip(
			"Demo-main/settings.gradle.kts" to "include(\":app\")\ninclude(\n  \":core:data\",\n  \":core:ui\"\n)\n",
			"Demo-main/app/src/main/java/A.kt" to "class A", "Demo-main/app/src/main/res/layout/main.xml" to "<x/>", "Demo-main/gradlew" to "#!/bin/sh",
		), target)
		val f = ProjectImporter.analyze(target)
		assertEquals(listOf(":app", ":core:data", ":core:ui"), f.modules)
		assertTrue(f.isGradle && !f.hasWrapper && f.kotlinFiles == 1 && f.layouts == 1 && !f.usesCompose)
		assertTrue(File(target, "gradlew").canExecute())
	}

	@Test fun hostileOrBrokenArchivesLeaveNothing() {
		val dir = tempDir()
		val target = File(dir, "x")
		expect<IOException> { ProjectImporter.unzip(zip("a/ok.txt" to "1", "../../evil.txt" to "x"), target) }
		expect<IOException> { ProjectImporter.unzip(ByteArrayInputStream("<html>not found</html>".toByteArray()), target) }
		assertFalse(target.exists())
		assertEquals(0, dir.list()!!.size)
	}
}
