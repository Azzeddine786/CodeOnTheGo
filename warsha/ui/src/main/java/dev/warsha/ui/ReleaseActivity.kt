package dev.warsha.ui

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
import android.text.InputType
import dev.warsha.engine.artifact.ArtifactInfo
import dev.warsha.engine.artifact.ArtifactInspector
import dev.warsha.engine.release.CheckStatus
import dev.warsha.engine.release.ReleaseAudit
import java.io.File

/** Google Play Release Readiness Report for any APK or AAB, plus install and launch for signed APKs. */
class ReleaseActivity : BaseActivity() {
	private var info: ArtifactInfo? = null
	private var lastCode: Long? = null
	private val confirmed = HashSet<String>()

	override fun onCreate(b: Bundle?) {
		super.onCreate(b)
		show()
		intent.getStringExtra(EXTRA_FILE)?.let { path -> load { File(path) } }
	}

	private fun load(find: () -> File) = background({ ArtifactInspector.inspect(find()) }) {
		info = it
		lastCode = null
		confirmed.clear()
		show()
		if (intent.getBooleanExtra(EXTRA_INSTALL, false) && it.installable) { intent.removeExtra(EXTRA_INSTALL); install(it.file) }
	}


	private fun show() {
		screen(getString(R.string.warsha_release_center))
		val a = info
		Warsha.host.openProject()?.let { p ->
			body.button(getString(R.string.warsha_newest_file), primary = a == null) { load { Warsha.host.hooks(p).outputs(p).firstOrNull() ?: throw java.io.IOException(getString(R.string.warsha_no_output)) } }
		}
		body.button(getString(R.string.warsha_pick_file)) { pick { u -> load { copyIn(u) } } }
		if (a == null) return
		val report = ReleaseAudit.run(a, lastPublishedVersionCode = lastCode, confirmed = confirmed)
		body.text(getString(if (report.ready) R.string.warsha_ready_yes else R.string.warsha_ready_no), 22f, if (report.ready) Tone.OK else Tone.BAD, bold = true, top = 20)
		body.card { describe(a) }
		if (a.installable) body.button(getString(R.string.warsha_install)) { install(a.file) }

		for ((status, title, tint) in listOf(
			Triple(CheckStatus.FAILED, R.string.warsha_cs_FAILED, Tone.BAD), Triple(CheckStatus.UNVERIFIED, R.string.warsha_cs_UNVERIFIED, Tone.WARN),
			Triple(CheckStatus.WARNING, R.string.warsha_cs_WARNING, Tone.WARN), Triple(CheckStatus.PASSED, R.string.warsha_cs_PASSED, Tone.OK),
		)) {
			val list = report.of(status)
			if (list.isEmpty()) continue
			body.text("${getString(title)} (${list.size})", 18f, tint, bold = true, top = 24)
			for (c in list) body.card(top = 8) {
				text(c.id, 14f, bold = true)
				text(c.detail, 14f, top = 2)
				c.action?.let { text(it, 14f, Tone.MUTED, top = 4) }
			}
		}

		val code = body.field(getString(R.string.warsha_last_code), lastCode?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
		body.heading(getString(R.string.warsha_i_confirm))
		for ((id, label) in listOf("privacy-policy" to R.string.warsha_mc_privacy_policy, "data-safety" to R.string.warsha_mc_data_safety, "content-rating" to R.string.warsha_mc_content_rating, "tested-on-device" to R.string.warsha_mc_tested_on_device)) {
			body.check(getString(label), id in confirmed) { if (it) confirmed.add(id) else confirmed.remove(id) }
		}
		body.button(getString(R.string.warsha_check_again), top = 16) { lastCode = code.text.toString().toLongOrNull(); show() }
		body.button(getString(R.string.warsha_share)) { shareText(report.toMarkdown()) }
	}

	// ---- install ----

	private fun install(apk: File) {
		if (!packageManager.canRequestPackageInstalls()) {
			startActivity(Intent(ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
			return
		}
		background({
			val installer = packageManager.packageInstaller
			val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setSize(apk.length()) })
			installer.openSession(id).use { s ->
				s.openWrite("app.apk", 0, apk.length()).use { o -> apk.inputStream().use { it.copyTo(o) }; s.fsync(o) }
				// The installer fills in the result, so this one intent has to be mutable. It names our own class explicitly.
				val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
				s.commit(PendingIntent.getActivity(this, id, Intent(this, ReleaseActivity::class.java).setAction(ACTION_INSTALL_STATUS), flags).intentSender)
			}
		}) {}
	}

	override fun onNewIntent(i: Intent) {
		super.onNewIntent(i)
		if (i.action != ACTION_INSTALL_STATUS) return
		val pkg = i.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
		when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
			PackageInstaller.STATUS_PENDING_USER_ACTION -> @Suppress("DEPRECATION") i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)?.let(::startActivity)
			PackageInstaller.STATUS_SUCCESS -> {
				toast(getString(R.string.warsha_installed, pkg))
				packageManager.getLaunchIntentForPackage(pkg)?.let { open -> body.button("${getString(R.string.warsha_launch)}: $pkg", primary = true) { startActivity(open) } }
			}
			else -> toast(getString(R.string.warsha_install_failed, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()))
		}
	}

	companion object {
		const val EXTRA_FILE = "file"
		const val EXTRA_INSTALL = "install"
		private const val ACTION_INSTALL_STATUS = "dev.warsha.ui.INSTALL_STATUS"
	}
}
