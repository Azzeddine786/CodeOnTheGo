package dev.warsha.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/** The one place that links every tool of the IDE. */
class HubActivity : BaseActivity() {
	override fun onCreate(b: Bundle?) { super.onCreate(b); screen(getString(R.string.warsha_center)) }

	// Rebuilt on return: the project may have been closed, or its sync may have ended, in between.
	override fun onResume() { super.onResume(); show() }

	private fun show() {
		screen(getString(R.string.warsha_center))
		val project = Warsha.host.openProject()
		if (project == null) body.note(getString(R.string.warsha_no_project)) else {
			body.text(project.name, 20f, bold = true)
			body.button(getString(R.string.warsha_back_to_editor), primary = true) { Warsha.host.openEditor(this) }
			tile(R.string.warsha_agents, R.string.warsha_tile_agents) { startActivity(Intent(this, AgentsActivity::class.java).putExtra(AgentsActivity.EXTRA_PROJECT, project.path)) }
			if (Warsha.host.appModules().isEmpty()) body.note(getString(R.string.warsha_not_synced), 12) else {
				tile(R.string.warsha_build_center, R.string.warsha_tile_build) { open(BuildActivity::class.java) }
				tile(R.string.warsha_tests_center, R.string.warsha_tile_tests) { open(TestsActivity::class.java) }
			}
		}
		tile(R.string.warsha_release_center, R.string.warsha_tile_release) { open(ReleaseActivity::class.java) }
		tile(R.string.warsha_signing, R.string.warsha_tile_signing) { open(SigningActivity::class.java) }
		tile(R.string.warsha_sdk_manager, R.string.warsha_tile_sdk) { open(SdkActivity::class.java) }
		body.button(getString(R.string.warsha_terminal), top = 20) { Warsha.host.openTerminal(this) }
		if (project != null) body.button(getString(R.string.warsha_logcat)) { Warsha.host.openAppLogs(this) }
		body.button(getString(R.string.warsha_settings)) { open(AiSettingsActivity::class.java) }
	}

	private fun tile(title: Int, about: Int, tap: () -> Unit) = body.card(tap = tap) {
		text(getString(title), bold = true)
		text(getString(about), 14f, Tone.MUTED, top = 2)
	}

	private fun open(target: Class<out Activity>) = startActivity(Intent(this, target))
}
