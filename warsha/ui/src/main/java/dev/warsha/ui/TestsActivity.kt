package dev.warsha.ui

import android.graphics.Typeface
import android.view.View
import dev.warsha.engine.build.AppModule
import dev.warsha.engine.build.TestReport
import dev.warsha.engine.build.TestStatus
import java.io.File

class TestsActivity : JobActivity() {
	override val tests = true

	override fun choose(project: File, module: AppModule) {
		body.button(getString(R.string.warsha_run_tests), primary = true, top = 16) { CenterJob.start(project, module, null); show() }
		body.note(getString(R.string.warsha_device_tests_note), 16)
	}

	override fun finished(job: CenterJob) {
		val report = job.tests
		// Gradle fails the build when a test fails; then the tests are the news, not the build.
		if (report == null || report.cases.isEmpty()) { if (outcome(job)) body.text(getString(R.string.warsha_no_tests), top = 8) } else show(job, report)
		body.button(getString(R.string.warsha_run_tests), top = 24) { prepare() }
	}

	private fun show(job: CenterJob, r: TestReport) {
		body.text(getString(R.string.warsha_tests_summary, r.count(TestStatus.PASSED), r.count(TestStatus.FAILED), r.count(TestStatus.SKIPPED)), 20f, if (r.passed) Tone.OK else Tone.BAD, bold = true)
		if (r.unreadable.isNotEmpty()) body.text(r.unreadable.joinToString(), 14f, Tone.WARN)
		if (r.count(TestStatus.FAILED) > 0) body.button(getString(R.string.warsha_fix_with_agents), primary = true) { fix(job) }
		for (c in r.cases.sortedBy { it.status != TestStatus.FAILED }) body.card(top = 8) {
			text("${c.className.substringAfterLast('.')}.${c.name}", 14f, when (c.status) { TestStatus.PASSED -> Tone.OK; TestStatus.FAILED -> Tone.BAD; TestStatus.SKIPPED -> Tone.MUTED }, bold = true).textDirection = View.TEXT_DIRECTION_LTR
			c.failure?.let { text(it.lines().take(12).joinToString("\n"), 12f, top = 4).apply { typeface = Typeface.MONOSPACE; textDirection = View.TEXT_DIRECTION_LTR } }
		}
		body.button(getString(R.string.warsha_share), top = 16) { shareText(r.cases.joinToString("\n") { "${it.status} ${it.className}.${it.name} (${it.seconds}s)${it.failure?.let { f -> "\n$f" } ?: ""}" }) }
	}
}
