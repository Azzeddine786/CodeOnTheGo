package dev.warsha.engine.agents

import dev.warsha.engine.CancelToken
import dev.warsha.engine.CancelledException
import dev.warsha.engine.ai.AiException
import dev.warsha.engine.ai.AiProvider
import dev.warsha.engine.ai.AiRequest
import dev.warsha.engine.ai.Author
import dev.warsha.engine.ai.Message
import dev.warsha.engine.ai.StopReason
import dev.warsha.engine.ai.ToolResult
import dev.warsha.engine.build.BuildDiagnostics
import dev.warsha.engine.build.BuildUnavailableException
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** @property inputPrice price per million tokens, entered by the user; without it no cost is shown. */
data class ModelBinding(val provider: AiProvider, val model: String, val inputPrice: Double? = null, val outputPrice: Double? = null)

/**
 * The Autonomous Supervisor. Drives one run: plan, execute tasks, verify with a real build, repair, report.
 * [execute] returns whenever nothing more can happen without the user, the network or a later time, and can be
 * called again on the same or a reloaded [RunState] to continue from the last checkpoint.
 */
class Supervisor(
	private val store: RunStore,
	val run: RunState,
	private val models: Map<ModelTier, ModelBinding>,
	private val ide: IdeHooks,
	private val isOnline: () -> Boolean = { true },
	private val clock: () -> Long = System::currentTimeMillis,
	private val stallTimeoutMs: Long = 10 * 60_000L,
	private val retryBaseMs: Long = 2_000L,
	private val onUpdate: (RunState) -> Unit = {},
) {
	private val lock = Any()
	private val locks = FileLocks()
	private val workspace = Workspace(File(run.config.projectDir), ide)
	private val tools = ToolBox(run, workspace, ide, locks, ::audit)
	private val stop = CancelToken()
	private val active = ConcurrentHashMap<String, Pair<CancelToken, Long>>()
	@Volatile private var pauseRequested = false

	init {
		// A reloaded run must own its unapplied edits again before other tasks may touch those files.
		run.tasks.filter { !it.status.terminal }.forEach { t -> t.pending.keys.forEach { locks.acquire(it, t.id) } }
	}

	/** Finishes nothing abruptly on disk: the last checkpoint stays valid and [execute] can continue later. */
	fun pause() { pauseRequested = true; stopWork() }

	fun cancel() {
		pauseRequested = false
		stopWork()
		synchronized(lock) {
			if (run.status.terminal) return
			run.tasks.filter { !it.status.terminal }.forEach { it.status = TaskStatus.CANCELLED; store.save(run, it) }
			run.status = RunStatus.CANCELLED
			audit("User", "cancel", "")
			save()
		}
	}

	private fun stopWork() { stop.cancel(); active.values.forEach { it.first.cancel() } }

	/** Records the user's review of a task's proposal. Paths not in [approvedPaths] are dropped. */
	fun review(taskId: String, approvedPaths: Set<String>, comment: String = "") = synchronized(lock) {
		val t = requireNotNull(run.task(taskId)) { "No task $taskId" }
		check(t.status == TaskStatus.WAITING_APPROVAL) { "Task $taskId is not waiting for review" }
		val rejected = t.pending.keys - approvedPaths
		rejected.forEach { t.pending.remove(it) }
		t.seen.clear()
		t.approvedHash = if (t.pending.isEmpty()) null else Workspace.exactHash(t.pending.values)
		if (rejected.isNotEmpty()) {
			// A partial approval would apply a patch the agent never intended as a whole, so it gets to revise.
			t.rejection = "Rejected: ${rejected.joinToString()}." + (if (comment.isBlank()) "" else " Comment: $comment") +
				(if (t.pending.isEmpty()) "" else " Approved and kept: ${t.pending.keys.joinToString()}.")
		}
		t.status = TaskStatus.PENDING
		audit("User", "review", "$taskId approved=${t.pending.keys} rejected=$rejected $comment")
		if (run.status == RunStatus.WAITING_APPROVAL) run.status = RunStatus.READY
		store.save(run, t)
		onUpdate(run)
	}

	fun raiseTokenLimit(limit: Long) = synchronized(lock) { run.tokenLimit = limit; save() }

	fun execute(): RunStatus {
		if (run.status.terminal) return run.status
		if (!run.config.consentToSendFiles) throw IllegalStateException("The user has not agreed to send project files to an AI provider")
		synchronized(lock) {
			run.status = RunStatus.RUNNING
			run.note = ""
			if (ide.builder() != null) run.tasks.filter { it.status == TaskStatus.WAITING_BUILD }.forEach { it.status = TaskStatus.PENDING; store.save(run, it) }
			if (run.tasks.isEmpty()) {
				run.tasks.add(TaskState(ToolBox.PLAN_ID, "Plan", AgentRole.MANAGER, run.config.goal))
				store.save(run, run.tasks.first())
			}
			save()
		}
		val pool = Executors.newFixedThreadPool(run.config.parallelism.coerceIn(1, 4)) { r -> Thread(r, "warsha-agent").apply { isDaemon = true } }
		val finished = LinkedBlockingQueue<String>()
		val status = try {
			loop(pool, finished)
		} catch (e: CancelledException) {
			if (run.status == RunStatus.CANCELLED) RunStatus.CANCELLED else RunStatus.PAUSED
		} finally {
			pool.shutdown()
			pool.awaitTermination(30, TimeUnit.SECONDS)
		}
		return synchronized(lock) {
			if (run.status != RunStatus.CANCELLED) run.status = status
			save()
			run.status
		}
	}

	private fun loop(pool: java.util.concurrent.ExecutorService, finished: LinkedBlockingQueue<String>): RunStatus {
		while (true) {
			if (stop.isCancelled) {
				while (active.isNotEmpty()) finished.poll(200, TimeUnit.MILLISECONDS)?.let { active.remove(it) }
				throw CancelledException()
			}
			var verifyNow = false
			synchronized(lock) {
				skipOrphans()
				val overBudget = run.usage.total >= run.tokenLimit
				val open = run.tasks.filter { !it.status.terminal }
				if (active.isEmpty()) {
					if (open.isEmpty()) {
						if (run.tasks.any { it.role != AgentRole.MANAGER && it.status == TaskStatus.DONE } && run.verify != VerifyStatus.PASSED && run.verify != VerifyStatus.FAILED && run.config.verifyTasks.isNotEmpty() && (ide.builder() != null || ide.canBuildLater)) {
							if (ide.builder() == null) return RunStatus.WAITING_BUILD
							verifyNow = true
						} else return conclude()
					} else if (overBudget) {
						run.note = "Token limit reached: ${run.usage.total} of ${run.tokenLimit}"
						return RunStatus.BUDGET_EXCEEDED
					} else if (open.none(::unblocked)) return if (open.any { it.status == TaskStatus.WAITING_APPROVAL }) RunStatus.WAITING_APPROVAL else RunStatus.WAITING_BUILD
				}
				if (!verifyNow) {
					val ready = open.filter { unblocked(it) && !active.containsKey(it.id) && it.notBefore <= clock() }
					if (ready.isNotEmpty() && active.isEmpty() && !isOnline()) { run.note = "No network connection"; return RunStatus.WAITING_NETWORK }
					if (!overBudget) for (t in ready.take(run.config.parallelism.coerceIn(1, 4) - active.size)) {
						val token = CancelToken()
						active[t.id] = token to clock()
						t.status = TaskStatus.RUNNING
						store.save(run, t)
						pool.execute { try { work(t, token) } finally { finished.add(t.id) } }
					}
					onUpdate(run)
				}
			}
			if (verifyNow) { if (verify()) continue else return RunStatus.WAITING_BUILD }
			finished.poll(250, TimeUnit.MILLISECONDS)?.let { active.remove(it) }
			for ((id, e) in active) if (clock() - e.second > stallTimeoutMs && run.task(id)?.currentAction?.startsWith("run_") != true) {
				audit("Supervisor", "stalled", id)
				e.first.cancel()
			}
		}
	}

	/** Can run now or after a retry delay. A pending task behind one that awaits review is blocked, not runnable. */
	private fun unblocked(t: TaskState) = t.status == TaskStatus.PENDING && t.dependsOn.all { run.task(it)?.status == TaskStatus.DONE }

	private fun skipOrphans() {
		do {
			val orphans = run.tasks.filter { t -> !t.status.terminal && t.dependsOn.any { d -> run.task(d)?.status.let { it != null && it.terminal && it != TaskStatus.DONE } } }
			orphans.forEach { it.status = TaskStatus.SKIPPED; it.error = "A task it depends on did not finish"; store.save(run, it) }
		} while (orphans.isNotEmpty())
	}

	private fun conclude(): RunStatus {
		if (run.config.verifyTasks.isNotEmpty() && run.verify == VerifyStatus.NOT_RUN) run.verify = VerifyStatus.UNAVAILABLE
		val failed = run.tasks.filter { it.status != TaskStatus.DONE && !it.id.startsWith(ToolBox.FIX_PREFIX) }
		val status = if (failed.isNotEmpty() || run.verify == VerifyStatus.FAILED) RunStatus.FAILED else RunStatus.COMPLETED
		audit("Supervisor", "finished", "$status verify=${run.verify} tokens=${run.usage.total}")
		return status
	}

	// ---- one agent ----

	private fun work(t: TaskState, cancel: CancelToken) {
		try {
			converse(t, cancel)
		} catch (e: CancelledException) {
			synchronized(lock) {
				if (stop.isCancelled) { if (!t.status.terminal) t.status = TaskStatus.PENDING; store.save(run, t) }
				else retry(t, "No progress for ${stallTimeoutMs / 60_000} minutes", null)
			}
		} catch (e: AiException) {
			synchronized(lock) { if (e.retryable) retry(t, e.message!!, e.retryAfterMs) else end(t, TaskStatus.FAILED, error = e.message) }
		} catch (e: Throwable) {
			// Includes OutOfMemoryError, a real possibility on a phone: the task must still reach a final state.
			synchronized(lock) { end(t, TaskStatus.FAILED, error = "${e.javaClass.simpleName}: ${e.message}") }
		} finally {
			t.currentAction = ""
			onUpdate(run)
		}
	}

	private fun retry(t: TaskState, why: String, after: Long?) {
		// Being offline is not the provider's fault and must not use up attempts.
		if (isOnline() && ++t.networkRetries > MAX_RETRIES) return end(t, TaskStatus.FAILED, error = "Gave up after $MAX_RETRIES retries: $why")
		t.notBefore = clock() + (after ?: (retryBaseMs shl minOf(t.networkRetries, 7)))
		t.status = TaskStatus.PENDING
		audit("Supervisor", "retry", "${t.id} #${t.networkRetries}: $why")
		store.save(run, t)
	}

	private fun end(t: TaskState, status: TaskStatus, summary: String = t.summary, error: String? = null) {
		t.status = status
		t.summary = summary
		t.error = error
		t.partialResults.clear()
		t.pending.clear()
		locks.release(t.id)
		audit(t.role.title, status.name.lowercase(), "${t.id}: ${error ?: summary}")
		store.save(run, t)
	}

	private fun converse(t: TaskState, cancel: CancelToken) {
		val model = models[t.role.tier] ?: models.getValue(ModelTier.STANDARD)
		if (t.messages.isEmpty()) synchronized(lock) { t.messages.add(Message(Author.USER, brief(t))); store.save(run, t) }
		while (true) {
			cancel.check()
			val last = t.messages.last()
			if (last.author == Author.ASSISTANT) {
				if (last.toolCalls.isEmpty()) {
					// The model stopped without finishing; ask once, then accept what it said as the outcome.
					val asked = t.messages.count { it.author == Author.USER && it.text == NUDGE }
					if (asked >= 2) return synchronized(lock) { end(t, TaskStatus.FAILED, last.text, "The agent stopped without calling finish") }
					synchronized(lock) { t.messages.add(Message(Author.USER, NUDGE)); store.save(run, t) }
				} else if (!runTools(t, last, cancel)) return
			}
			if (t.steps >= run.config.maxStepsPerTask) return synchronized(lock) { end(t, TaskStatus.FAILED, error = "Step limit of ${run.config.maxStepsPerTask} reached") }
			if (run.usage.total >= run.tokenLimit) return synchronized(lock) { t.status = TaskStatus.PENDING; store.save(run, t) }

			compact(t)
			t.currentAction = "thinking"
			onUpdate(run)
			val r = model.provider.complete(AiRequest(model.model, ToolSpecs.system(t.role), t.messages.toList(), ToolSpecs.of(t.role, ide.canRunApp)), cancel)
			active.computeIfPresent(t.id) { _, v -> v.first to clock() }
			synchronized(lock) {
				t.steps++
				t.networkRetries = 0
				run.usage += r.usage
				if (model.inputPrice != null && model.outputPrice != null) {
					run.cost = (run.cost ?: 0.0) + (r.usage.input * model.inputPrice + r.usage.output * model.outputPrice) / 1_000_000
				}
				if (r.stop == StopReason.REFUSED) return end(t, TaskStatus.FAILED, r.message.text, "The model declined this request")
				t.messages.add(r.message)
				store.save(run, t)
			}
		}
	}

	/** @return false when the task ended or must wait. Results are saved one by one, so a crash never repeats a finished call. */
	private fun runTools(t: TaskState, turn: Message, cancel: CancelToken): Boolean {
		for (call in turn.toolCalls.drop(t.partialResults.size)) {
			cancel.check()
			t.currentAction = listOfNotNull(call.name, (call.args["path"] ?: call.args["query"] ?: call.args["tasks"])?.toString()?.take(80)).joinToString(" ")
			audit(t.role.title, "tool", t.currentAction)
			onUpdate(run)
			val outcome = tools.execute(t, call, cancel)
			active.computeIfPresent(t.id) { _, v -> v.first to clock() }
			synchronized(lock) {
				when (outcome) {
					is Outcome.Result -> { t.partialResults.add(ToolResult(call.id, call.name, outcome.text, outcome.isError)); store.save(run, t) }
					is Outcome.NeedsApproval -> {
						t.status = TaskStatus.WAITING_APPROVAL
						audit("Supervisor", "approval-needed", "${t.id}: ${t.pending.keys.joinToString()}")
						store.save(run, t)
						return false
					}
					is Outcome.NeedsBuild -> {
						t.status = TaskStatus.WAITING_BUILD
						audit("Supervisor", "waiting-build", t.id)
						store.save(run, t)
						return false
					}
					is Outcome.Finished -> {
						end(t, if (outcome.success) TaskStatus.DONE else TaskStatus.FAILED, outcome.summary, if (outcome.success) null else "The agent reported failure")
						run.repairs.lastOrNull { it.taskId == t.id }?.summary = outcome.summary
						return false
					}
					is Outcome.Plan -> {
						outcome.tasks.forEach { store.save(run, it) }
						run.tasks.addAll(outcome.tasks)
						end(t, TaskStatus.DONE, outcome.tasks.joinToString("\n") { "${it.id}: ${it.title} (${it.role.title})" })
						return false
					}
				}
			}
		}
		synchronized(lock) {
			t.messages.add(Message(Author.USER, toolResults = t.partialResults.toList()))
			t.partialResults.clear()
			store.save(run, t)
		}
		return true
	}

	private fun brief(t: TaskState): String = buildString {
		if (t.role == AgentRole.MANAGER) {
			append("Goal from the user:\n").append(run.config.goal).append("\n\n")
			append(if (ide.builder() == null && !ide.canBuildLater) "Build tools are not available on this device, so nothing can be compiled or tested here.\n" else "After the last task these Gradle tasks run automatically: ${run.config.verifyTasks}.\n")
			append("\nProject files:\n").append(workspace.list(null, 200).joinToString("\n").ifEmpty { "(empty project)" })
		} else {
			append("Overall goal: ").append(run.config.goal).append("\n\nYour task: ").append(t.title).append("\n").append(t.instructions)
			val done = t.dependsOn.mapNotNull { run.task(it) }.filter { it.summary.isNotBlank() }
			if (done.isNotEmpty()) append("\n\nResults of earlier tasks:\n").append(done.joinToString("\n") { "- ${it.title}: ${it.summary.take(1500)}" })
		}
	}.let(SecretScanner::redact)

	/** Drops old tool output in batches once the conversation grows, which keeps cost bounded and caches useful. */
	private fun compact(t: TaskState) {
		fun size() = t.messages.sumOf { m -> m.text.length + m.toolResults.sumOf { it.content.length } }
		if (size() <= MAX_CONTEXT_CHARS) return
		for (i in 0 until t.messages.size - 4) {
			if (size() <= MAX_CONTEXT_CHARS / 2) break
			val m = t.messages[i]
			if (m.toolResults.none { it.content.length > 400 }) continue
			t.messages[i] = m.copy(toolResults = m.toolResults.map { if (it.content.length > 400) it.copy(content = "[old output dropped, ${it.content.length} characters; call the tool again if needed]") else it })
		}
		t.seen.clear()
	}

	// ---- build and repair loop ----

	/** @return false when the build could not start and has to wait for the editor. */
	private fun verify(): Boolean {
		synchronized(lock) {
			val last = run.repairs.lastOrNull()?.let { run.task(it.taskId) }
			if (run.verify == VerifyStatus.REPAIRING && last != null && last.status == TaskStatus.FAILED && last.applied.isEmpty()) {
				// Nothing changed on disk, so another build would only cost minutes and battery.
				run.verify = VerifyStatus.FAILED
				run.note = "The repair agent found no fix: ${last.summary.ifBlank { last.error.orEmpty() }}"
				save()
				return true
			}
			run.verify = VerifyStatus.RUNNING
			save()
		}
		val r = try {
			tools.build(run.config.verifyTasks, stop, "Supervisor")
		} catch (e: BuildUnavailableException) {
			run.note = e.message.orEmpty()
			return false
		}
		synchronized(lock) {
			if (r.success) { run.verify = VerifyStatus.PASSED; run.repairs.lastOrNull()?.failureAfter = "fixed"; save(); return true }
			val now = BuildDiagnostics.fingerprint(r.diagnostics)
			run.repairs.lastOrNull()?.let { a ->
				a.failureAfter = now
				if (now == a.failureBefore) rollBack(a)
			}
			if (run.repairs.size >= run.config.maxRepairAttempts) {
				run.verify = VerifyStatus.FAILED
				run.note = "Still failing after ${run.repairs.size} repair attempts: ${r.errors.firstOrNull()?.message ?: "see build output"}"
				audit("Supervisor", "repair-limit", run.note)
				save()
				return true
			}
			run.verify = VerifyStatus.REPAIRING
			val id = "${ToolBox.FIX_PREFIX}${run.repairs.size + 1}"
			val history = run.repairs.filter { it.rolledBack }.joinToString("\n") { "- ${it.summary}" }
			val t = TaskState(
				id, "Repair build (${run.repairs.size + 1}/${run.config.maxRepairAttempts})", AgentRole.GRADLE,
				"`gradle ${run.config.verifyTasks.joinToString(" ")}` failed. Find the cause and fix it, then call finish; the build is repeated for you.\n\n" +
					tools.describe(r) + if (history.isEmpty()) "" else "\n\nThese fixes changed nothing and were rolled back. Do not repeat them:\n$history",
			)
			run.repairs.add(RepairAttempt(id, now))
			run.tasks.add(t)
			store.save(run, t)
		}
		return true
	}

	/** A fix that leaves the same failure is undone, so failed guesses never pile up in the project. */
	private fun rollBack(a: RepairAttempt) {
		val t = run.task(a.taskId) ?: return
		if (t.applied.isEmpty()) return
		val kept = t.applied.asReversed().filter { workspace.revert(it) == ApplyResult.CONFLICT }
		a.rolledBack = true
		a.patchHash?.let { run.failedPatches.add(it) }
		audit("Supervisor", "rollback", "${a.taskId}: ${t.applied.map { it.path }}" + if (kept.isEmpty()) "" else " kept because edited since: ${kept.map { it.path }}")
		t.applied.clear()
		store.save(run, t)
	}

	private fun audit(actor: String, action: String, detail: String) = store.audit(run.id, AuditEntry(clock(), actor, action, detail))

	private fun save() { store.save(run); onUpdate(run) }

	companion object {
		private const val MAX_RETRIES = 5
		private const val MAX_CONTEXT_CHARS = 160_000
		private const val NUDGE = "Continue with the tools. If the task is complete or cannot be done, call finish."
	}
}
