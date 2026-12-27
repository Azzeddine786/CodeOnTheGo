package dev.warsha.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.appcompat.app.AlertDialog
import dev.warsha.engine.agents.IdeHooks
import dev.warsha.engine.agents.ApprovalMode
import dev.warsha.engine.agents.RunConfig
import dev.warsha.engine.agents.RunReport
import dev.warsha.engine.agents.RunState
import dev.warsha.engine.agents.RunStatus
import dev.warsha.engine.agents.Supervisor
import dev.warsha.engine.agents.TaskStatus
import dev.warsha.engine.agents.VerifyStatus
import dev.warsha.engine.build.BuildPlan
import dev.warsha.engine.project.ProjectImporter
import java.io.File
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale

/** Agent Control Center for one project. */
class AgentsActivity : BaseActivity() {
	private lateinit var project: File
	private var runId: String? = null
	private var composing = false
	private var draft: String? = null
	private val main = Handler(Looper.getMainLooper())
	private var refreshQueued = false

	private val listener: (RunState) -> Unit = { r ->
		// Agents report many small steps a second; one redraw a second is enough.
		if (r.id == runId) main.post { if (!refreshQueued) { refreshQueued = true; main.postDelayed(::refresh, 1000) } }
	}

	private fun refresh() {
		if (touching) { main.postDelayed(::refresh, 300); return }
		refreshQueued = false
		if (!isDestroyed && !composing) load()
	}

	override fun onCreate(b: Bundle?) { super.onCreate(b); read(intent) }

	override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); read(i) }

	private fun read(i: Intent) {
		project = File(i.getStringExtra(EXTRA_PROJECT)!!)
		runId = i.getStringExtra(AgentService.EXTRA_RUN)
		draft = i.getStringExtra(EXTRA_GOAL)
		composing = false
		if (draft != null) compose()
	}

	override fun onStart() {
		super.onStart()
		AgentService.listeners.add(listener)
		if (!composing) load()
	}

	override fun onStop() { AgentService.listeners.remove(listener); super.onStop() }

	private fun load() = background({
		val id = runId ?: Warsha.store.list().firstOrNull { it.config.projectDir == project.path }?.id
		id?.let { AgentService.state(it) }
	}) { run -> runId = run?.id; if (run == null) compose() else show(run) }

	// ---- new run ----

	private fun compose() {
		composing = true
		screen(project.name)
		val facts = body.note(getString(R.string.warsha_checking))
		background({ ProjectImporter.analyze(project) }) { f -> facts.text = getString(R.string.warsha_facts, f.modules.size, f.kotlinFiles, f.javaFiles, f.layouts) }
		val goal = body.field(getString(R.string.warsha_goal), draft.orEmpty(), type = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, lines = 5, hint = getString(R.string.warsha_goal_hint))
		val auto = body.check(getString(R.string.warsha_auto_safe))
		body.note(getString(R.string.warsha_auto_safe_note), 0)
		val provider = Warsha.settings.kind.title ?: getString(R.string.warsha_provider_compatible)
		val consent = body.check(getString(R.string.warsha_consent, provider))
		body.note(getString(R.string.warsha_consent_note), 0)
		body.button(getString(R.string.warsha_start), primary = true, top = 20) {
			when {
				goal.text.isBlank() -> toast(getString(R.string.warsha_need_goal))
				!consent.isChecked -> toast(getString(R.string.warsha_need_consent))
				else -> start(goal.text.toString().trim(), auto.isChecked)
			}
		}
	}

	private fun start(goal: String, auto: Boolean) = background({
		// The module and flavor selected in the editor; the generic names serve until the first sync has ended.
		val verify = Warsha.host.appModules().firstOrNull().takeIf { Warsha.host.openProject() == project }?.let(BuildPlan::verification) ?: listOf("assembleDebug", "testDebugUnitTest")
		if (Warsha.settings.models() == null) null else Warsha.store.create(
			RunConfig(goal, project.path, true, if (auto) ApprovalMode.AUTO_SAFE else ApprovalMode.REVIEW_ALL, verify, maxTotalTokens = Warsha.settings.tokenLimit),
		)
	}) { run ->
		if (run == null) { toast(getString(R.string.warsha_need_provider)); startActivity(Intent(this, AiSettingsActivity::class.java)); return@background }
		runId = run.id
		composing = false
		draft = null
		AgentService.run(this, run.id)
		show(run)
	}

	// ---- running and finished runs ----

	private fun show(run: RunState) {
		val y = scrollPosition
		screen(project.name)
		val waiting = run.tasks.filter { it.status == TaskStatus.WAITING_APPROVAL }
		val live = AgentService.current?.run?.id == run.id
		val status = if (live && run.status != RunStatus.WAITING_APPROVAL) RunStatus.RUNNING else if (!live && run.status == RunStatus.RUNNING) RunStatus.PAUSED else run.status

		body.text(run.config.goal)
		body.text(label(status), 20f, when (status) { RunStatus.FAILED -> Tone.BAD; RunStatus.WAITING_APPROVAL, RunStatus.WAITING_BUILD, RunStatus.BUDGET_EXCEEDED -> Tone.WARN; else -> Tone.ACCENT }, bold = true, top = 16)
		run.progress.let { p ->
			if (p == null) { if (!status.terminal) body.note(getString(R.string.warsha_planning)) } else {
				body.put(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = p.second; progress = p.first }, 6)
				body.note(getString(R.string.warsha_progress, p.first, p.second))
			}
		}
		if (run.note.isNotBlank()) body.text(run.note, 14f, Tone.WARN, top = 6)
		body.note(verifyLabel(run.verify))
		val nf = NumberFormat.getIntegerInstance()
		body.note(getString(R.string.warsha_tokens, nf.format(run.usage.total), nf.format(run.tokenLimit)))
		run.cost?.let { body.note(getString(R.string.warsha_cost, String.format(Locale.getDefault(), "%.3f", it))) }

		for (t in waiting) body.button(getString(R.string.warsha_review_changes, t.pendingPaths().size) + "\n" + t.title, primary = true, top = 14) {
			startActivity(Intent(this, ReviewActivity::class.java).putExtra(AgentService.EXTRA_RUN, run.id).putExtra(ReviewActivity.EXTRA_TASK, t.id))
		}
		controls(run, status, waiting.isNotEmpty())

		body.heading(getString(R.string.warsha_agents))
		for (t in run.tasks) body.card {
			text(t.title, bold = true)
			text("${t.role.title} \u2022 ${label(t.status)}", 14f, when (t.status) { TaskStatus.DONE -> Tone.OK; TaskStatus.FAILED -> Tone.BAD; TaskStatus.WAITING_APPROVAL -> Tone.WARN; else -> Tone.MUTED }, top = 2)
			if (t.status == TaskStatus.RUNNING && t.currentAction.isNotEmpty()) text(t.currentAction, 14f, top = 4)
			val files = (t.appliedPaths() + t.pendingPaths()).distinct()
			if (files.isNotEmpty()) text(files.joinToString("\n"), 13f, Tone.MUTED, top = 4)
			(t.error ?: t.summary.takeIf { t.status.terminal })?.takeIf { it.isNotBlank() }?.let { text(it, 14f, if (t.error != null) Tone.BAD else Tone.TEXT, top = 6) }
		}
		body.button(getString(R.string.warsha_activity_log), top = 20) { showLog(run.id) }
		body.button(getString(R.string.warsha_report)) {
			val md = RunReport.markdown(run)
			AlertDialog.Builder(this).setTitle(R.string.warsha_report).setMessage(md).setPositiveButton(R.string.warsha_share) { _, _ -> shareText(md) }.setNegativeButton(R.string.warsha_close, null).show()
		}
		scrollPosition = y
	}

	private fun controls(run: RunState, status: RunStatus, reviewWaiting: Boolean) {
		when (status) {
			RunStatus.RUNNING -> body.button(getString(R.string.warsha_pause), top = 14) { AgentService.current?.pause() }
			RunStatus.PAUSED, RunStatus.WAITING_NETWORK, RunStatus.WAITING_BUILD, RunStatus.READY -> body.button(getString(R.string.warsha_resume), primary = !reviewWaiting, top = 14) { resume(run.id) }
			RunStatus.BUDGET_EXCEEDED -> body.button(getString(R.string.warsha_raise_limit), primary = true, top = 14) {
				offline(run.id, { it.raiseTokenLimit(it.run.usage.total + Warsha.settings.tokenLimit) }) { resume(run.id) }
			}
			else -> Unit
		}
		if (status.terminal) body.button(getString(R.string.warsha_new_run), primary = true, top = 14) { runId = null; compose() }
		else body.button(getString(R.string.warsha_stop_run)) {
			val live = AgentService.current?.takeIf { it.run.id == run.id }
			if (live != null) background({ live.cancel() }) { load() } else offline(run.id, { it.cancel() }) { load() }
		}
	}

	private fun resume(id: String) { AgentService.run(this, id); main.postDelayed({ if (!isDestroyed) load() }, 500) }

	/** Changes a run that is not executing. */
	private fun offline(id: String, change: (Supervisor) -> Unit, done: () -> Unit) = background({ change(Supervisor(Warsha.store, Warsha.store.load(id)!!, emptyMap(), IdeHooks.of(null))) }) { done() }

	private fun showLog(id: String) = background({ Warsha.store.auditLog(id).takeLast(400) }) { log ->
		val f = DateFormat.getTimeInstance(DateFormat.MEDIUM)
		val text = log.asReversed().joinToString("\n\n") { "${f.format(Date(it.time))}  ${it.actor} \u2022 ${it.action}\n${it.detail}" }
		AlertDialog.Builder(this).setTitle(R.string.warsha_activity_log).setMessage(text).setPositiveButton(R.string.warsha_share) { _, _ -> shareText(text) }.setNegativeButton(R.string.warsha_close, null).show()
	}

	private fun verifyLabel(v: VerifyStatus) = getString(
		when (v) {
			VerifyStatus.NOT_RUN -> R.string.warsha_vf_NOT_RUN
			VerifyStatus.UNAVAILABLE -> R.string.warsha_vf_UNAVAILABLE
			VerifyStatus.RUNNING -> R.string.warsha_vf_RUNNING
			VerifyStatus.REPAIRING -> R.string.warsha_vf_REPAIRING
			VerifyStatus.PASSED -> R.string.warsha_vf_PASSED
			VerifyStatus.FAILED -> R.string.warsha_vf_FAILED
		},
	)

	companion object {
		const val EXTRA_PROJECT = "project"
		const val EXTRA_GOAL = "goal"
	}
}
