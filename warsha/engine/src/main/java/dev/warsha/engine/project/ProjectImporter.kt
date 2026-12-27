package dev.warsha.engine.project

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

data class ProjectFacts(
	val name: String,
	val isGradle: Boolean,
	val hasWrapper: Boolean,
	val modules: List<String>,
	val kotlinFiles: Int,
	val javaFiles: Int,
	val layouts: Int,
	val usesCompose: Boolean,
)

object ProjectImporter {
	private const val MAX_BYTES = 2L shl 30
	private const val MAX_ENTRIES = 200_000

	/** Accepts the forms people paste: full URL, with or without .git, a branch link, or owner/repo. */
	fun githubArchiveUrl(input: String): Pair<String, String> {
		val m = Regex("^(?:https?://)?(?:www\\.)?(?:github\\.com/)?([\\w.-]+)/([\\w.-]+?)(?:\\.git)?(?:/tree/([^\\s?#]+?))?/?$").find(input.trim())
			?: throw IllegalArgumentException("Not a GitHub repository address")
		val (owner, repo, ref) = m.destructured
		require(owner !in setOf("github.com", "http:", "https:")) { "Not a GitHub repository address" }
		return repo to "https://github.com/$owner/$repo/archive/${ref.ifEmpty { "HEAD" }}.zip"
	}

	/** Unpacks a source archive, dropping GitHub's single top folder. Nothing is left behind if it fails. */
	fun unzip(input: InputStream, target: File, onProgress: (files: Int) -> Unit = {}): File {
		require(!target.exists() || target.list().isNullOrEmpty()) { "Folder already exists: ${target.name}" }
		val staging = File(target.absoluteFile.parentFile, ".import-${System.nanoTime()}")
		if (!staging.mkdirs()) throw IOException("Cannot create ${staging.parent}")
		try {
			val base = staging.canonicalPath + File.separator
			var bytes = 0L
			var files = 0
			var entries = 0
			val buf = ByteArray(1 shl 16)
			ZipInputStream(input.buffered()).use { z ->
				while (true) {
					val e = z.nextEntry ?: break
					if (++entries > MAX_ENTRIES) throw IOException("Too many files in the archive")
					val f = File(staging, e.name)
					if (!(f.canonicalPath + File.separator).startsWith(base)) throw IOException("Unsafe path in the archive: ${e.name}")
					if (e.isDirectory) { f.mkdirs(); continue }
					f.parentFile!!.mkdirs()
					f.outputStream().use { o ->
						while (true) {
							val n = z.read(buf)
							if (n < 0) break
							bytes += n
							if (bytes > MAX_BYTES) throw IOException("The archive is larger than 2 GB")
							o.write(buf, 0, n)
						}
					}
					onProgress(++files)
				}
			}
			if (files == 0) throw IOException("The archive is empty or not a ZIP file")
			val top = staging.listFiles()!!.singleOrNull()?.takeIf { it.isDirectory } ?: staging
			target.delete()
			if (!top.renameTo(target)) throw IOException("Cannot move the project to ${target.path}")
			File(target, "gradlew").takeIf { it.isFile }?.setExecutable(true)
			return target
		} finally {
			staging.deleteRecursively()
		}
	}

	fun analyze(root: File): ProjectFacts {
		val settings = listOf("settings.gradle.kts", "settings.gradle").map { File(root, it) }.firstOrNull { it.isFile }
		val includes = settings?.readText()?.let { text ->
			Regex("(?m)^\\s*include\\s*\\(?([^)\\n]*(?:\\n\\s+[\"'][^)\\n]*)*)").findAll(text).flatMap { m -> Regex("[\"'](:?[\\w.:-]+)[\"']").findAll(m.groupValues[1]).map { it.groupValues[1] } }.toList()
		}.orEmpty()
		var kt = 0
		var java = 0
		var layouts = 0
		var compose = false
		root.walkTopDown().onEnter { it.name !in setOf(".git", ".gradle", "build", "node_modules") }.filter { it.isFile }.forEach { f ->
			when {
				f.extension == "kt" -> kt++
				f.extension == "java" -> java++
				f.extension == "xml" && f.parentFile.name.startsWith("layout") -> layouts++
				f.name.startsWith("build.gradle") -> if (!compose && Regex("compose\\s*=\\s*true|kotlin\\.plugin\\.compose").containsMatchIn(f.readText())) compose = true
			}
		}
		return ProjectFacts(root.name, settings != null || File(root, "build.gradle").isFile || File(root, "build.gradle.kts").isFile, File(root, "gradle/wrapper/gradle-wrapper.jar").isFile, includes, kt, java, layouts, compose)
	}
}
