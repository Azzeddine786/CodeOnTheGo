package dev.warsha.ui

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import dev.warsha.engine.artifact.ArtifactInfo
import dev.warsha.engine.artifact.SigningStatus
import dev.warsha.engine.build.AppModule
import dev.warsha.engine.build.BuildGoal
import dev.warsha.engine.build.Severity
import java.io.File

/** Shared by the build and testing centers: pick a module, watch a job, send a failure to the agents. */
abstract class JobActivity : KeyActivity() {
	private val main = Handler(Looper.getMainLooper())
	private var clock: TextView? = null
	private var output: TextView? = null
	protected var module: AppModule? = null
	protected abstract val tests: Boolean

	protected abstract fun choose(project: File, module: AppModule)
	protected abstract fun finished(job: CenterJob)

	private val tick = object : Runnable {
		override fun run() {
			val job = CenterJob.current ?: return
			if (!job.running) return show()
			clock?.text = getString(R.string.warsha_building, DateUtils.formatElapsedTime(job.seconds))
			output?.text = job.lastLines(30)
			main.postDelayed(this, 500)
		}
	}

	override fun onStart() { super.onStart(); show() }
	override fun onStop() { main.removeCallbacks(tick); super.onStop() }

	protected fun show() {
		main.removeCallbacks(tick)
		screen(getString(if (tests) R.string.warsha_tests_center else R.string.warsha_build_center))
		val project = Warsha.host.openProject()
		val job = CenterJob.current?.takeIf { (it.goal == null) == tests || it.running }
		when {
			job?.running == true -> watch(job)
			job != null && job.project == project -> finished(job)
			else -> prepare()
		}
	}

	protected fun prepare() {
		screen(getString(if (tests) R.string.warsha_tests_center else R.string.warsha_build_center))
		val project = Warsha.host.openProject() ?: return body.note(getString(R.string.warsha_no_project)).let {}
		val all = Warsha.host.appModules()
		val m = all.firstOrNull { it.path == module?.path } ?: all.firstOrNull() ?: return body.note(getString(R.string.warsha_not_synced)).let {}
		module = m
		body.note(getString(R.string.warsha_module))
		body.button("${m.path}  (${m.selectedVariant})", top = 4) {
			if (all.size > 1) AlertDialog.Builder(this).setItems(all.map { it.path }.toTypedArray()) { _, i -> module = all[i]; prepare() }.show()
		}
		choose(project, m)
	}

	private fun watch(job: CenterJob) {
		clock = body.text(getString(R.string.warsha_building, DateUtils.formatElapsedTime(job.seconds)), 20f, Tone.ACCENT, bold = true)
		body.button(getString(R.string.warsha_cancel)) { job.cancel.cancel() }
		output = body.text(job.lastLines(30), 12f, Tone.MUTED, top = 14).apply { typeface = Typeface.MONOSPACE; textDirection = View.TEXT_DIRECTION_LTR }
		main.postDelayed(tick, 500)
	}

	/** Headline and errors. @return whether the job ended well. */
	protected fun outcome(job: CenterJob): Boolean {
		val time = DateUtils.formatElapsedTime(job.seconds)
		val r = job.result
		if (r == null || !r.success) {
			val title = if (job.cancel.isCancelled) getString(R.string.warsha_build_cancelled) else getString(R.string.warsha_build_failed, time)
			body.text(title, 20f, Tone.BAD, bold = true)
			job.error?.let { body.text(it.message ?: it.javaClass.simpleName, 14f, top = 6) }
			if (r != null && !r.cancelled) {
				for (d in r.errors.take(20)) body.card(top = 8) {
					d.file?.let { text(it.removePrefix(job.project.path + "/") + (d.line?.let { l -> ":$l" } ?: ""), 13f, Tone.MUTED).textDirection = View.TEXT_DIRECTION_LTR }
					text(d.message, 14f, top = 2)
				}
				if (r.errors.isEmpty()) body.text(r.outputTail.takeLast(3000), 12f, Tone.MUTED, top = 8).apply { typeface = Typeface.MONOSPACE; textDirection = View.TEXT_DIRECTION_LTR }
				body.button(getString(R.string.warsha_fix_with_agents), primary = true, top = 16) { fix(job) }
			}
			return false
		}
		body.text(getString(R.string.warsha_build_ok, time), 20f, Tone.OK, bold = true)
		return true
	}

	protected fun fix(job: CenterJob) {
		val errors = job.result?.diagnostics.orEmpty().filter { it.severity == Severity.ERROR }.take(8).joinToString("\n") { "- ${it.toString().replace(job.project.path + "/", "")}" }
		val goal = "${getString(R.string.warsha_fix_goal)}\n${errors.ifEmpty { job.result?.outputTail?.takeLast(1500).orEmpty() }}"
		startActivity(Intent(this, AgentsActivity::class.java).putExtra(AgentsActivity.EXTRA_PROJECT, job.project.path).putExtra(AgentsActivity.EXTRA_GOAL, goal))
	}
}

class BuildActivity : JobActivity() {
	override val tests = false
	private var goal = BuildGoal.DEBUG_APK

	private fun label(g: BuildGoal) = getString(
		when (g) {
			BuildGoal.DEBUG_APK -> R.string.warsha_goal_DEBUG_APK
			BuildGoal.RELEASE_APK_UNSIGNED -> R.string.warsha_goal_RELEASE_APK_UNSIGNED
			BuildGoal.RELEASE_APK_SIGNED -> R.string.warsha_goal_RELEASE_APK_SIGNED
			BuildGoal.DEBUG_AAB -> R.string.warsha_goal_DEBUG_AAB
			BuildGoal.RELEASE_AAB_UNSIGNED -> R.string.warsha_goal_RELEASE_AAB_UNSIGNED
			BuildGoal.RELEASE_AAB_SIGNED -> R.string.warsha_goal_RELEASE_AAB_SIGNED
		},
	)

	override fun choose(project: File, module: AppModule) {
		val group = RadioGroup(this)
		for (g in BuildGoal.entries) group.addView(RadioButton(this).apply {
			id = View.generateViewId()
			text = label(g)
			textSize = 16f
			minHeight = dp(48)
			setTextColor(color(Tone.TEXT))
			isChecked = g == goal
			setOnClickListener { goal = g }
		})
		body.addView(group, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
		val clean = body.check(getString(R.string.warsha_clean_first))
		body.button(getString(R.string.warsha_build_action), primary = true, top = 16) {
			if (goal.sign) chooseKey { _, key -> CenterJob.start(project, module, goal, clean.isChecked, key); show() }
			else { CenterJob.start(project, module, goal, clean.isChecked); show() }
		}
	}

	override fun finished(job: CenterJob) {
		if (outcome(job)) {
			job.goal?.let { body.note(label(it)) }
			if (job.artifacts.isEmpty()) body.text(getString(R.string.warsha_no_output), 14f, Tone.WARN, top = 8)
			for (a in job.artifacts) artifact(a)
		}
		body.button(getString(R.string.warsha_build_action), top = 24) { prepare() }
	}

	private fun artifact(a: ArtifactInfo) = body.card {
		describe(a)
		if (a.signingStatus == SigningStatus.UNSIGNED) text(getString(R.string.warsha_unsigned_note), 14f, Tone.WARN, top = 6)
		if (a.installable) button(getString(R.string.warsha_install), primary = true) { startActivity(Intent(context, ReleaseActivity::class.java).putExtra(ReleaseActivity.EXTRA_FILE, a.file.path).putExtra(ReleaseActivity.EXTRA_INSTALL, true)) }
		button(getString(R.string.warsha_export)) { saveAs(a.file.name) { u -> background({ copyOut(a.file, u) }) { toast(getString(R.string.warsha_saved)) } } }
		button(getString(R.string.warsha_share)) { Warsha.host.shareFile(this@BuildActivity, a.file) }
		button(getString(R.string.warsha_release_center)) { startActivity(Intent(context, ReleaseActivity::class.java).putExtra(ReleaseActivity.EXTRA_FILE, a.file.path)) }
	}
}

/** Name, identity, SDK levels, signing state, size and location of a built file. */
internal fun LinearLayout.describe(a: ArtifactInfo) {
	fun line(s: String, size: Float, tone: Tone, bold: Boolean = false) = addView(TextView(context).apply {
		text = s
		textSize = size
		setTextColor(context.color(tone))
		if (bold) typeface = Typeface.DEFAULT_BOLD
	})
	line(a.file.name, 16f, Tone.TEXT, true)
	line(
		listOf(
			a.packageName, "${a.versionName ?: "?"} (${a.versionCode ?: "?"})", "minSdk ${a.minSdk ?: "?"}, targetSdk ${a.targetSdk ?: "?"}",
			"${a.type}, ${a.signingStatus}${if (a.signature.schemes.isEmpty()) "" else a.signature.schemes.joinToString(prefix = " (", postfix = ")")}",
			Formatter.formatFileSize(context, a.sizeBytes), a.file.parent.orEmpty(),
		).joinToString("\n"),
		14f, Tone.MUTED,
	)
}
