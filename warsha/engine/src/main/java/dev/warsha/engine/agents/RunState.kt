package dev.warsha.engine.agents

import dev.warsha.engine.ai.Message
import dev.warsha.engine.ai.ToolResult
import dev.warsha.engine.ai.Usage
import dev.warsha.engine.ai.toJson
import dev.warsha.engine.json.Json
import dev.warsha.engine.json.asArr
import dev.warsha.engine.json.asObj
import dev.warsha.engine.json.bool
import dev.warsha.engine.json.long
import dev.warsha.engine.json.str
import dev.warsha.engine.writeAtomically
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.CopyOnWriteArrayList

enum class RunStatus(val terminal: Boolean = false) {
	READY, RUNNING, WAITING_APPROVAL, WAITING_NETWORK, PAUSED, BUDGET_EXCEEDED,

	/** Everything left needs a build, and the project is not open in the editor. */
	WAITING_BUILD,
	COMPLETED(true), FAILED(true), CANCELLED(true),
}

enum class TaskStatus(val terminal: Boolean = false) {
	PENDING, RUNNING, WAITING_APPROVAL, WAITING_BUILD, DONE(true), FAILED(true), SKIPPED(true), CANCELLED(true),
}

enum class ApprovalMode {
	/** Every change set waits for the user. */
	REVIEW_ALL,

	/** Ordinary source edits apply at once; build scripts, manifest changes and deletions still wait. */
	AUTO_SAFE,
}

enum class VerifyStatus { NOT_RUN, UNAVAILABLE, RUNNING, REPAIRING, PASSED, FAILED }

data class RunConfig(
	val goal: String,
	val projectDir: String,
	/** The user agreed that project files may be sent to the selected AI provider. */
	val consentToSendFiles: Boolean,
	val approval: ApprovalMode = ApprovalMode.REVIEW_ALL,
	val verifyTasks: List<String> = emptyList(),
	val maxRepairAttempts: Int = 4,
	val maxTotalTokens: Long = 400_000,
	val maxStepsPerTask: Int = 40,
	val parallelism: Int = 2,
)

data class RepairAttempt(
	val taskId: String,
	val failureBefore: String,
	var failureAfter: String? = null,
	var patchHash: String? = null,
	var summary: String = "",
	var rolledBack: Boolean = false,
) {
	fun toJson() = mapOf("taskId" to taskId, "before" to failureBefore, "after" to failureAfter, "patch" to patchHash, "summary" to summary, "rolledBack" to rolledBack)

	companion object {
		fun fromJson(v: Any?) = v.asObj().let { RepairAttempt(it.str("taskId")!!, it.str("before")!!, it.str("after"), it.str("patch"), it.str("summary").orEmpty(), it.bool("rolledBack") == true) }
	}
}

class TaskState(
	val id: String,
	val title: String,
	val role: AgentRole,
	val instructions: String,
	val dependsOn: List<String> = emptyList(),
) {
	@Volatile var status = TaskStatus.PENDING
	@Volatile var currentAction = ""
	var steps = 0
	var networkRetries = 0
	var notBefore = 0L
	var summary = ""
	var error: String? = null
	val messages = ArrayList<Message>()

	/** Results for the tool calls of the last assistant message that already ran. */
	val partialResults = ArrayList<ToolResult>()

	// Read by the UI while the agent works, hence the concurrent collections.
	val pending = ConcurrentSkipListMap<String, FileChange>()
	val applied = CopyOnWriteArrayList<FileChange>()

	// Copies for readers on other threads. Kotlin's toList() reads the size first and then iterates, which throws
	// when a one-element collection is emptied in between.
	fun pendingPaths(): List<String> = ArrayList(pending.keys)
	fun pendingChanges(): List<FileChange> = ArrayList(pending.values)
	fun appliedPaths(): List<String> = ArrayList(applied).map { it.path }.distinct()

	/** Identifies the exact edits the user approved; any later edit by the agent makes it stale. */
	var approvedHash: String? = null
	var rejection: String? = null

	/** Content hashes of files whose text is still in the conversation. Not persisted: rereading is harmless. */
	val seen = HashMap<String, String>()
	val repeats = HashMap<String, Int>()

	fun toJson(): Map<String, Any?> = mapOf(
		"id" to id, "title" to title, "role" to role.name, "instructions" to instructions, "dependsOn" to dependsOn,
		"status" to status.name, "steps" to steps, "networkRetries" to networkRetries, "notBefore" to notBefore,
		"summary" to summary, "error" to error, "approvedHash" to approvedHash, "rejection" to rejection,
		"messages" to messages.map { it.toJson() }, "partial" to partialResults.map { it.toJson() },
		"pending" to pending.values.map(::change), "applied" to applied.map(::change),
	)

	companion object {
		private fun change(c: FileChange) = mapOf("path" to c.path, "before" to c.before, "after" to c.after)
		private fun change(v: Any?) = v.asObj().let { FileChange(it.str("path")!!, it.str("before"), it.str("after")) }

		fun fromJson(m: Map<String, Any?>) = TaskState(
			m.str("id")!!, m.str("title")!!, AgentRole.valueOf(m.str("role")!!), m.str("instructions")!!, m["dependsOn"].asArr().map { it as String },
		).apply {
			status = TaskStatus.valueOf(m.str("status")!!)
			steps = m.long("steps")!!.toInt()
			networkRetries = m.long("networkRetries")!!.toInt()
			notBefore = m.long("notBefore")!!
			summary = m.str("summary").orEmpty()
			error = m.str("error")
			approvedHash = m.str("approvedHash")
			rejection = m.str("rejection")
			m["messages"].asArr().mapTo(messages) { Message.fromJson(it) }
			m["partial"].asArr().mapTo(partialResults) { Message.toolResult(it) }
			m["pending"].asArr().map { change(it) }.forEach { pending[it.path] = it }
			m["applied"].asArr().mapTo(applied) { change(it) }
		}
	}
}

class RunState(val id: String, val config: RunConfig, val createdAt: Long) {
	@Volatile var status = RunStatus.READY
	@Volatile var verify = VerifyStatus.NOT_RUN
	var tokenLimit = config.maxTotalTokens
	var usage = Usage()
	var cost: Double? = null
	var note = ""
	// Copy-on-write because the UI reads these while agents run.
	val tasks = CopyOnWriteArrayList<TaskState>()
	val repairs = CopyOnWriteArrayList<RepairAttempt>()
	val failedPatches = LinkedHashSet<String>()
	private var restarts = 0
	private var tokensAtRestart = -1L

	/**
	 * Call before continuing on its own a run whose process died. False once that happened [MAX_RESTARTS] times
	 * without any progress: another try would most likely end the process again, right when the app is opened.
	 */
	fun mayRestart(): Boolean {
		if (status != RunStatus.RUNNING) return true
		restarts = if (usage.total == tokensAtRestart) restarts + 1 else 1
		tokensAtRestart = usage.total
		return restarts <= MAX_RESTARTS
	}

	fun task(id: String) = tasks.firstOrNull { it.id == id }

	/** Counted from finished work, never estimated: null until the plan exists. */
	val progress: Pair<Int, Int>?
		get() {
			val work = tasks.filter { it.role != AgentRole.MANAGER }
			if (work.isEmpty()) return null
			val verifyStep = if (config.verifyTasks.isNotEmpty() && verify != VerifyStatus.UNAVAILABLE) 1 else 0
			return work.count { it.status == TaskStatus.DONE } + (if (verifyStep == 1 && verify == VerifyStatus.PASSED) 1 else 0) to work.size + verifyStep
		}

	fun toJson(): Map<String, Any?> = mapOf(
		"id" to id, "createdAt" to createdAt, "status" to status.name, "verify" to verify.name, "tokenLimit" to tokenLimit, "cost" to cost, "note" to note,
		"usage" to listOf(usage.input, usage.output, usage.cached), "taskIds" to tasks.map { it.id },
		"repairs" to repairs.map { it.toJson() }, "failedPatches" to failedPatches,
		"restarts" to restarts, "tokensAtRestart" to tokensAtRestart,
		"config" to config.run {
			mapOf(
				"goal" to goal, "projectDir" to projectDir, "consent" to consentToSendFiles, "approval" to approval.name, "verifyTasks" to verifyTasks,
				"maxRepair" to maxRepairAttempts, "maxTokens" to maxTotalTokens, "maxSteps" to maxStepsPerTask, "parallelism" to parallelism,
			)
		},
	)

	companion object {
		const val MAX_RESTARTS = 3

		fun fromJson(m: Map<String, Any?>, loadTask: (String) -> TaskState): RunState {
			val c = m["config"].asObj()
			val config = RunConfig(
				c.str("goal")!!, c.str("projectDir")!!, c.bool("consent") == true, ApprovalMode.valueOf(c.str("approval")!!),
				c["verifyTasks"].asArr().map { it as String }, c.long("maxRepair")!!.toInt(), c.long("maxTokens")!!, c.long("maxSteps")!!.toInt(), c.long("parallelism")!!.toInt(),
			)
			return RunState(m.str("id")!!, config, m.long("createdAt")!!).apply {
				status = RunStatus.valueOf(m.str("status")!!)
				verify = VerifyStatus.valueOf(m.str("verify")!!)
				tokenLimit = m.long("tokenLimit")!!
				cost = (m["cost"] as? Number)?.toDouble()
				note = m.str("note").orEmpty()
				restarts = m.long("restarts")?.toInt() ?: 0
				tokensAtRestart = m.long("tokensAtRestart") ?: -1
				m["usage"].asArr().map { (it as Number).toLong() }.let { usage = Usage(it[0], it[1], it[2]) }
				m["taskIds"].asArr().mapTo(tasks) { loadTask(it as String) }
				m["repairs"].asArr().mapTo(repairs) { RepairAttempt.fromJson(it) }
				m["failedPatches"].asArr().mapTo(failedPatches) { it as String }
			}
		}
	}
}

data class AuditEntry(val time: Long, val actor: String, val action: String, val detail: String)

/**
 * Checkpoints on disk: runs/<id>/run.json, one file per task, and an append-only audit log. Each write is
 * atomic and a task is saved before the run that refers to it, so a kill at any moment leaves a loadable run.
 */
class RunStore(folder: () -> File) {
	constructor(dir: File) : this({ dir })

	private val dir by lazy(folder)

	fun create(config: RunConfig, now: Long = System.currentTimeMillis()): RunState =
		RunState("${now.toString(36)}-${UUID.randomUUID().toString().take(6)}", config, now).also { save(it) }

	@Synchronized
	fun save(run: RunState, vararg changed: TaskState) {
		changed.forEach { File(folder(run.id), "task-${fileName(it.id)}.json").writeAtomically(Json.write(it.toJson())) }
		File(folder(run.id), "run.json").writeAtomically(Json.write(run.toJson()))
	}

	/** Work that was in flight when the process died returns to PENDING and resumes from its last checkpoint. */
	fun load(id: String): RunState? {
		val f = File(folder(id), "run.json")
		if (!f.isFile) return null
		val run = RunState.fromJson(Json.parse(f.readText()).asObj()) { t ->
			TaskState.fromJson(Json.parse(File(folder(id), "task-${fileName(t)}.json").readText()).asObj())
		}
		run.tasks.filter { it.status == TaskStatus.RUNNING }.forEach { it.status = TaskStatus.PENDING }
		return run
	}

	fun list(): List<RunState> = dir.listFiles().orEmpty().filter { it.isDirectory }
		.mapNotNull { d -> runCatching { load(d.name) }.getOrNull() }.sortedByDescending { it.createdAt }

	/** Runs the system interrupted: they were active, and nobody paused or finished them. */
	fun interrupted(): List<RunState> = list().filter { it.status == RunStatus.RUNNING || it.status == RunStatus.WAITING_NETWORK }

	fun delete(id: String) { folder(id).deleteRecursively() }

	@Synchronized
	fun audit(runId: String, e: AuditEntry) {
		val f = File(folder(runId), "audit.jsonl")
		f.parentFile.mkdirs()
		f.appendText(Json.write(mapOf("t" to e.time, "actor" to e.actor, "action" to e.action, "detail" to SecretScanner.redact(e.detail).take(2000))) + "\n")
	}

	fun auditLog(runId: String): List<AuditEntry> = File(folder(runId), "audit.jsonl").takeIf { it.isFile }?.readLines().orEmpty().mapNotNull { l ->
		// The last line may be cut off if the process died while appending.
		runCatching { Json.parse(l).asObj().let { AuditEntry(it.long("t")!!, it.str("actor")!!, it.str("action")!!, it.str("detail")!!) } }.getOrNull()
	}

	private fun folder(id: String): File {
		require(Regex("[A-Za-z0-9-]+").matches(id)) { "Bad run id" }
		return File(dir, id)
	}

	private fun fileName(taskId: String) = taskId.replace(Regex("[^A-Za-z0-9_-]"), "_")
}
