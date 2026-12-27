package dev.warsha.engine.agents

import dev.warsha.engine.sha256
import dev.warsha.engine.writeAtomically
import java.io.File
import java.io.IOException

class WorkspaceException(message: String) : RuntimeException(message)

enum class ChangeKind { CREATE, MODIFY, DELETE }

/** A proposed edit. [before] is the content it was based on and doubles as the undo copy. */
data class FileChange(val path: String, val before: String?, val after: String?) {
	val kind get() = when { before == null -> ChangeKind.CREATE; after == null -> ChangeKind.DELETE; else -> ChangeKind.MODIFY }
	fun diff() = UnifiedDiff.render(path, before, after)

	/** Files that run code during a build, change what the app may do, or destroy work. */
	val sensitive: Boolean
		get() = kind == ChangeKind.DELETE || path.startsWith("gradle/") || path.startsWith(".") || "/buildSrc/" in "/$path" ||
			SENSITIVE.matches(path.substringAfterLast('/'))

	private companion object {
		val SENSITIVE = Regex("(?i).*\\.(gradle|kts|sh|bat|pro|toml|jar)|AndroidManifest\\.xml|gradlew|gradle\\.properties|CMakeLists\\.txt")
	}
}

enum class ApplyResult { APPLIED, ALREADY_APPLIED, CONFLICT }

/** The only door between agents and the disk: confined to the project root and blind to credentials. */
class Workspace(root: File, private val ide: IdeHooks? = null) {
	val root: File = root.canonicalFile

	init { require(this.root.isDirectory) { "Project folder not found: $root" } }

	fun normalize(path: String): String {
		val p = path.replace('\\', '/').removePrefix("./").trim()
		if (p.isEmpty() || p.startsWith("/") || p.contains('\u0000') || p.split('/').any { it == ".." || it == "" || it == "." }) {
			throw WorkspaceException("Path must be relative to the project: $path")
		}
		return p
	}

	private fun resolve(path: String): File {
		val p = normalize(path)
		if (isProtected(p)) throw WorkspaceException("Protected file: $p")
		val f = File(root, p)
		// Canonical path follows symlinks, so a link that leaves the project is caught here.
		if (!f.canonicalPath.startsWith(root.path + File.separator)) throw WorkspaceException("Path leaves the project: $p")
		return f
	}

	fun read(path: String): String? {
		val f = resolve(path)
		ide?.flush(f)
		return readFile(f)
	}

	private fun readFile(f: File): String? {
		if (!f.isFile) return null
		if (f.length() > MAX_FILE) throw WorkspaceException("File is too large (${f.length()} bytes)")
		val bytes = f.readBytes()
		if (bytes.take(8000).any { it == 0.toByte() }) throw WorkspaceException("Binary file")
		return try {
			// Strict decoding: replacing bad bytes would silently corrupt the file on the next write.
			Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
		} catch (e: java.nio.charset.CharacterCodingException) {
			throw WorkspaceException("File is not UTF-8 text")
		}
	}

	fun list(dir: String?, limit: Int = 400): List<String> {
		val start = if (dir.isNullOrBlank() || dir.trim() in setOf(".", "/", "./")) root else resolve(dir.trimEnd('/'))
		if (!start.isDirectory) throw WorkspaceException("Not a folder: $dir")
		return files(start).take(limit).toList()
	}

	fun search(query: String, limit: Int = 60): List<String> = buildList {
		for (p in files(root)) {
			val text = try { readFile(File(root, p)) } catch (e: WorkspaceException) { null } catch (e: IOException) { null } ?: continue
			text.lineSequence().forEachIndexed { i, l -> if (size < limit && l.contains(query, true)) add("$p:${i + 1}: ${l.trim().take(200)}") }
			if (size >= limit) break
		}
	}

	fun files(start: File = root): Sequence<String> = start.walkTopDown()
		.onEnter { it == start || (it.name !in SKIPPED_DIRS && !java.nio.file.Files.isSymbolicLink(it.toPath())) }
		.filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.filterNot(::isProtected)

	/** Applies when the file still has the content the change was based on; safe to repeat after a crash. */
	fun apply(c: FileChange): ApplyResult {
		val current = read(c.path)
		if (current == c.after) return ApplyResult.ALREADY_APPLIED
		if (current != c.before) return ApplyResult.CONFLICT
		val f = resolve(c.path)
		if (c.after == null) { if (!f.delete()) throw IOException("Cannot delete ${c.path}") } else f.writeAtomically(c.after)
		ide?.changed(f, c)
		return ApplyResult.APPLIED
	}

	fun revert(c: FileChange): ApplyResult = apply(FileChange(c.path, c.after, c.before))

	companion object {
		private const val MAX_FILE = 1L shl 20
		private val SKIPPED_DIRS = setOf(".git", ".gradle", ".idea", ".kotlin", "build", "node_modules", ".cxx")
		private val PROTECTED = Regex("(?i)(.*\\.(jks|keystore|p12|pfx|pem|key|wkb)|local\\.properties|keystore\\.properties|\\.env(\\..*)?|id_rsa.*|.*service-account.*\\.json)")

		fun isProtected(path: String): Boolean {
			val parts = path.split('/')
			return PROTECTED.matches(parts.last()) || parts.any { it == ".git" || it == ".gradle" }
		}

		/** Identity of an exact set of edits, used to bind an approval to what the user saw. */
		fun exactHash(changes: Collection<FileChange>): String =
			sha256(changes.sortedBy { it.path }.joinToString("\u0000") { "${it.path}\u0001${it.before?.let(::sha256)}\u0001${it.after?.let(::sha256)}" })

		/** Identity of a patch regardless of whitespace, so a failed fix is recognised when it is proposed again. */
		fun patchHash(changes: List<FileChange>): String = sha256(
			changes.sortedBy { it.path }.joinToString("\u0000") { "${it.path}\u0001${it.after?.replace(Regex("\\s+"), " ")?.trim()}" },
		).take(16)
	}
}
