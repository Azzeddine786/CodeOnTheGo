package dev.warsha.engine.agents

import dev.warsha.engine.CancelToken
import dev.warsha.engine.ai.ToolCall
import dev.warsha.engine.artifact.ArtifactInspector
import dev.warsha.engine.build.BuildDiagnostics
import dev.warsha.engine.build.BuildRequest
import dev.warsha.engine.build.BuildResult
import dev.warsha.engine.build.BuildUnavailableException
import dev.warsha.engine.build.GradleRunner
import dev.warsha.engine.json.asArr
import dev.warsha.engine.json.asObj
import dev.warsha.engine.json.bool
import dev.warsha.engine.json.long
import dev.warsha.engine.json.str
import dev.warsha.engine.release.ReleaseAudit
import dev.warsha.engine.sha256
import java.io.File
import java.io.IOException

internal sealed class Outcome {
	class Result(val text: String, val isError: Boolean = false) : Outcome()
	object NeedsApproval : Outcome()
	object NeedsBuild : Outcome()
	class Finished(val summary: String, val success: Boolean) : Outcome()
	class Plan(val tasks: List<TaskState>) : Outcome()
}

/** One writer per file across parallel agents, held until the writer's task ends. */
internal class FileLocks {
	private val owners = HashMap<String, String>()

	@Synchronized fun acquire(path: String, task: String): String? = owners.getOrPut(path) { task }.takeIf { it != task }
	@Synchronized fun release(task: String) { owners.values.removeAll { it == task } }
}

/** Executes tool calls for one run. Every path from model output to the disk or a process goes through here. */
internal class ToolBox(
	private val run: RunState,
	private val workspace: Workspace,
	private val ide: IdeHooks,
	private val locks: FileLocks,
	private val audit: (actor: String, action: String, detail: String) -> Unit,
) {
	private val buildLock = Any()

	fun execute(task: TaskState, call: ToolCall, cancel: CancelToken): Outcome {
		if (call.name !in task.role.tools) return error("The ${task.role.title} agent may not use ${call.name}.")
		if (call.malformed) return error("The arguments were cut off or invalid. Retry with a smaller edit.")
		val signature = sha256(call.name + call.args)
		val n = (task.repeats[signature] ?: 0) + 1
		task.repeats[signature] = n
		if (n > 3 && call.name !in setOf("finish", "run_gradle", "run_app", "read_app_log")) return error("This exact call was already made ${n - 1} times. Change your approach or finish with success=false.")
		return try {
			when (call.name) {
				"list_files" -> Outcome.Result(workspace.list(call.args.str("dir")).joinToString("\n").ifEmpty { "(no files)" })
				"read_file" -> read(task, call.args)
				"search_text" -> Outcome.Result(SecretScanner.redact(workspace.search(arg(call, "query")).joinToString("\n")).ifEmpty { "No matches." })
				"edit_file" -> edit(task, workspace.normalize(arg(call, "path")), arg(call, "old_text"), arg(call, "new_text"))
				"write_file" -> workspace.normalize(arg(call, "path")).let { propose(task, it, arg(call, "content")) }
				"delete_file" -> workspace.normalize(arg(call, "path")).let { if (current(task, it) == null) error("File does not exist: $it") else propose(task, it, null) }
				"run_gradle" -> gradle(task, call.args["tasks"].asArr().map { it.toString() }, cancel)
				"run_app" -> runApp(task, cancel)
				"read_app_log" -> Outcome.Result(ide.appLog()?.let(SecretScanner::redact) ?: "No log was received from the app.")
				"scan_secrets" -> scanSecrets()
				"audit_release" -> auditRelease()
				"finish" -> finish(task, arg(call, "summary"), call.args.bool("success") != false)
				"submit_plan" -> plan(call.args["tasks"].asArr().map { it.asObj() })
				else -> error("Unknown tool ${call.name}")
			}
		} catch (e: WorkspaceException) {
			error(e.message!!)
		} catch (e: IllegalArgumentException) {
			error(e.message ?: "Invalid arguments")
		} catch (e: IOException) {
			error("I/O error: ${e.message}")
		}
	}

	private fun error(text: String) = Outcome.Result(text, true)
	private fun arg(c: ToolCall, key: String) = c.args.str(key) ?: throw IllegalArgumentException("Missing argument: $key")

	/** What the file will contain once this task's proposals are applied. */
	private fun current(task: TaskState, path: String): String? = if (path in task.pending) task.pending.getValue(path).after else workspace.read(path)

	private fun read(task: TaskState, args: Map<String, Any?>): Outcome {
		val path = workspace.normalize(args.str("path") ?: throw IllegalArgumentException("Missing argument: path"))
		val text = current(task, path) ?: return error("File does not exist: $path")
		val from = args.long("from_line")?.toInt()
		val to = args.long("to_line")?.toInt()
		val key = "$path:$from:$to"
		val hash = sha256(text)
		if (task.seen.put(key, hash) == hash) return Outcome.Result("$path is unchanged since you read it above.")
		val lines = text.lines()
		val a = (from ?: 1).coerceIn(1, lines.size)
		val b = (to ?: lines.size).coerceIn(a, minOf(lines.size, a + MAX_LINES - 1))
		val body = lines.subList(a - 1, b).joinToString("\n")
		val more = if (b < lines.size || a > 1) "\n[lines $a-$b of ${lines.size}]" else ""
		return Outcome.Result(SecretScanner.redact(body) + more)
	}

	private fun edit(task: TaskState, path: String, old: String, new: String): Outcome {
		val text = current(task, path) ?: return error("File does not exist: $path")
		if (old.isEmpty()) return error("old_text is empty")
		val first = text.indexOf(old)
		if (first < 0) return error("old_text was not found in $path. Read the file again and copy the text exactly.")
		if (text.indexOf(old, first + 1) >= 0) return error("old_text occurs more than once in $path. Include more surrounding lines.")
		return propose(task, path, text.substring(0, first) + new + text.substring(first + old.length))
	}

	private fun propose(task: TaskState, path: String, after: String?): Outcome {
		if (Workspace.isProtected(path)) return error("Protected file: $path")
		if (after != null && SecretScanner.MARK in after) return error("The text contains a redaction mark. Use edit_file and leave the credential line out.")
		val base = task.pending[path]?.before ?: if (path in task.pending) null else workspace.read(path)
		if (after != null) {
			val known = SecretScanner.scan(base.orEmpty()).size
			if (SecretScanner.scan(after).size > known) return error("Refused: this would write a credential into $path. Read it from the environment or local.properties instead.")
		}
		locks.acquire(path, task.id)?.let { return error("$path is being edited by task '$it'. Work on something else or finish and say what is left.") }
		if (base == after) { task.pending.remove(path); return Outcome.Result("No change: $path already has this content.") }
		val change = FileChange(path, base, after)
		task.pending[path] = change
		task.repeats.clear()
		val (add, del) = UnifiedDiff.stats(change.before, change.after)
		audit(task.role.title, "propose", "${change.kind} $path (+$add -$del)")
		return Outcome.Result("Proposed ${change.kind.name.lowercase()} of $path (+$add -$del).")
	}

	/** Puts pending edits on disk, or reports why that cannot happen yet. Null means everything is applied. */
	private fun commit(task: TaskState): Outcome? {
		task.rejection?.let { note ->
			task.rejection = null
			return Outcome.Result("The user reviewed your edits. $note", true)
		}
		if (task.pending.isEmpty()) return null
		val changes = task.pending.values.toList()
		val hash = Workspace.patchHash(changes)
		if (hash in run.failedPatches) {
			task.pending.clear()
			return error("This exact patch was already tried and did not fix the failure. It was discarded; find a different cause.")
		}
		val allowed = task.approvedHash == Workspace.exactHash(changes) || (run.config.approval == ApprovalMode.AUTO_SAFE && changes.none { it.sensitive })
		if (!allowed) return Outcome.NeedsApproval
		val conflicts = ArrayList<String>()
		for (c in changes) {
			when (workspace.apply(c)) {
				ApplyResult.CONFLICT -> conflicts.add(c.path)
				ApplyResult.APPLIED, ApplyResult.ALREADY_APPLIED -> {
					task.applied.add(c)
					audit("Supervisor", "apply", "${c.kind} ${c.path} for ${task.id}")
				}
			}
			task.pending.remove(c.path)
		}
		task.approvedHash = null
		run.repairs.lastOrNull { it.taskId == task.id }?.patchHash = hash
		if (conflicts.isEmpty()) return null
		conflicts.forEach { p -> task.seen.keys.removeAll { it.startsWith("$p:") } }
		return error("Changed by someone else since you read it, so not applied: ${conflicts.joinToString()}. Read again and redo the edit.")
	}

	/** An allow list, because Gradle also accepts abbreviations: "pubRel" would run publishRelease. */
	private fun harmless(taskPath: String): Boolean {
		val name = taskPath.substringAfterLast(':')
		return AGENT_TASKS.matches(name) && !OUTWARD.containsMatchIn(name)
	}

	private fun gradle(task: TaskState, tasks: List<String>, cancel: CancelToken): Outcome {
		if (tasks.isEmpty() || tasks.any { !GradleRunner.TASK_NAME.matches(it) }) return error("Give Gradle task names only, without options.")
		tasks.firstOrNull { !harmless(it) }?.let { return error("Refused: '$it' is not a build, check or test task. Publishing, installing and other tasks are for the user to run.") }
		commit(task)?.let { return it }
		val r = try {
			build(tasks, cancel, task.role.title)
		} catch (e: BuildUnavailableException) {
			return if (ide.canBuildLater) Outcome.NeedsBuild else error("Build tools are not available on this device. Do not claim the project builds; say it was not verified.")
		}
		return Outcome.Result(describe(r), !r.success)
	}

	private fun runApp(task: TaskState, cancel: CancelToken): Outcome {
		commit(task)?.let { return it }
		if (ide.builder() == null) return if (ide.canBuildLater) Outcome.NeedsBuild else error("The app cannot be run here.")
		return synchronized(buildLock) {
			audit(task.role.title, "run-app", "")
			val r = ide.runApp(cancel)
			audit(task.role.title, "run-app-result", r.message)
			Outcome.Result(SecretScanner.redact(r.message), !r.started)
		}
	}

	fun build(tasks: List<String>, cancel: CancelToken, actor: String): BuildResult = synchronized(buildLock) {
		cancel.check()
		audit(actor, "gradle", tasks.joinToString(" "))
		val r = (ide.builder() ?: throw BuildUnavailableException("No build tools")).build(BuildRequest(workspace.root, tasks), cancel) {}
		cancel.check()
		audit(actor, "gradle-result", if (r.success) "SUCCESS in ${r.durationMs} ms" else "FAILED (exit ${r.exitCode}), ${r.errors.size} errors")
		r
	}

	fun describe(r: BuildResult): String {
		if (r.success) return "BUILD SUCCESSFUL in ${r.durationMs} ms"
		val list = r.errors.take(MAX_ERRORS)
		return buildString {
			append(if (r.timedOut) "BUILD TIMED OUT" else "BUILD FAILED (exit ${r.exitCode})").append('\n')
			list.forEach { d -> append("- ").append(d.toString().replace(workspace.root.path + "/", "")).append('\n') }
			if (r.errors.size > list.size) append("- and ${r.errors.size - list.size} more\n")
			val seen = HashSet<String>()
			for (d in list) {
				val path = d.file?.let { File(it) }?.takeIf { it.path.startsWith(workspace.root.path + "/") }?.relativeTo(workspace.root)?.invariantSeparatorsPath ?: continue
				val line = d.line ?: continue
				if (seen.size >= 5 || !seen.add("$path:${line / 20}")) continue
				val src = runCatching { workspace.read(path) }.getOrNull()?.lines() ?: continue
				append("\n$path:\n")
				for (i in maxOf(1, line - 8)..minOf(src.size, line + 8)) append(if (i == line) ">" else " ").append(i).append(": ").append(src[i - 1]).append('\n')
			}
			if (list.isEmpty()) append(r.outputTail.takeLast(3000))
		}.let(SecretScanner::redact)
	}

	private fun finish(task: TaskState, summary: String, success: Boolean): Outcome = commit(task) ?: Outcome.Finished(summary, success)

	private fun scanSecrets(): Outcome {
		val found = workspace.files().flatMap { p ->
			runCatching { workspace.read(p) }.getOrNull()?.let { t -> SecretScanner.scan(t).map { "$p:${it.line}: ${it.type}" } }.orEmpty()
		}.take(100).toList()
		return Outcome.Result(if (found.isEmpty()) "No exposed credentials found." else found.joinToString("\n"))
	}

	private fun auditRelease(): Outcome {
		val f = ide.outputs(workspace.root).firstOrNull() ?: return error("No APK or AAB has been built in this project.")
		return Outcome.Result(ReleaseAudit.run(ArtifactInspector.inspect(f)).toMarkdown())
	}

	private fun plan(items: List<Map<String, Any?>>): Outcome {
		require(items.size in 1..20) { "A plan needs 1 to 20 tasks." }
		val tasks = items.map { m ->
			val id = m.str("id").orEmpty()
			require(Regex("[A-Za-z0-9_-]{1,40}").matches(id) && id != PLAN_ID && !id.startsWith(FIX_PREFIX)) { "Invalid task id: '$id'" }
			val role = AgentRole.entries.firstOrNull { it.name == m.str("role") && it != AgentRole.MANAGER } ?: throw IllegalArgumentException("Unknown role for $id: ${m.str("role")}")
			val text = m.str("instructions").orEmpty()
			require(text.isNotBlank()) { "Task $id has no instructions." }
			TaskState(id, m.str("title") ?: id, role, text, m["depends_on"].asArr().map { it.toString() })
		}
		val ids = tasks.map { it.id }
		require(ids.toSet().size == ids.size) { "Task ids must be unique." }
		tasks.forEach { t -> t.dependsOn.forEach { require(it in ids) { "Task ${t.id} depends on unknown task $it." } } }
		val done = HashSet<String>()
		while (done.size < tasks.size) {
			val next = tasks.filter { it.id !in done && done.containsAll(it.dependsOn) }
			require(next.isNotEmpty()) { "The plan has circular dependencies." }
			next.forEach { done.add(it.id) }
		}
		return Outcome.Plan(tasks)
	}

	companion object {
		const val PLAN_ID = "plan"
		const val FIX_PREFIX = "fix-"
		private const val MAX_LINES = 600
		private const val MAX_ERRORS = 12
		private val AGENT_TASKS =
			Regex("(assemble|build|bundle|check|clean|compile|dependencies|dependencyInsight|generate|help|kapt|ksp|lint|merge|package|process|projects|tasks|test|verify)([A-Z0-9_-].*)?")
		private val OUTWARD = Regex("(?i)publish|upload|deploy|install")
	}
}
