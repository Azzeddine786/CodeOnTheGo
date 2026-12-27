package dev.warsha.ui

import android.os.Bundle
import android.text.format.Formatter
import androidx.appcompat.app.AlertDialog
import dev.warsha.engine.CancelToken
import dev.warsha.engine.CancelledException
import dev.warsha.engine.build.ToolStatus
import dev.warsha.engine.build.ToolchainProbe
import dev.warsha.engine.sdk.SdkCatalog
import dev.warsha.engine.sdk.SdkPackage
import dev.warsha.engine.sdk.SdkRepository

class SdkActivity : BaseActivity() {
	private val sdk get() = Warsha.host.toolchain().androidSdk!!
	private var catalog: SdkCatalog? = null
	private var download: CancelToken? = null

	override fun onCreate(b: Bundle?) { super.onCreate(b); show() }
	override fun onDestroy() { download?.cancel(); super.onDestroy() }

	private fun size(n: Long) = Formatter.formatFileSize(this, n)

	private fun show() {
		screen(getString(R.string.warsha_sdk_manager))
		body.note(getString(R.string.warsha_checking))
		// Starts each tool: a file that exists may still be blocked or built for another processor.
		background({ Triple(ToolchainProbe.probe(Warsha.host.toolchain()), SdkRepository(sdk).installed(), generateSequence(sdk) { it.parentFile }.first { it.exists() }.usableSpace) }) { (tools, installed, free) ->
			screen(getString(R.string.warsha_sdk_manager))
			body.heading(getString(R.string.warsha_sdk_tools))
			for (t in tools.checks) body.card(top = 8) {
				text(t.tool, bold = true)
				text(if (t.status == ToolStatus.OK) t.detail else "${t.status}: ${t.detail}", 14f, if (t.status == ToolStatus.OK) Tone.MUTED else Tone.BAD, top = 2)
			}
			body.heading(getString(R.string.warsha_sdk_installed))
			body.note(getString(R.string.warsha_sdk_free, size(free)))
			for (p in installed) body.card(top = 8) {
				text(p.path, bold = true)
				text("${p.revision}  \u2022  ${size(p.sizeBytes)}", 14f, Tone.MUTED, top = 2)
			}
			body.heading(getString(R.string.warsha_sdk_available))
			body.note(getString(R.string.warsha_sdk_note))
			val c = catalog
			if (c == null) body.button(getString(R.string.warsha_sdk_load)) {
				toast(getString(R.string.warsha_working))
				background({ SdkRepository(sdk).fetch(CancelToken()) }) { catalog = it; show() }
			} else for (p in c.packages.filter { a -> installed.none { it.path == a.path } }) body.card(top = 8) {
				text("${p.name} (${p.path})", bold = true)
				text(getString(R.string.warsha_download_size, size(p.sizeBytes)), 14f, Tone.MUTED, top = 2)
				button(getString(R.string.warsha_install)) { accept(p, c.licenses[p.licenseId].orEmpty()) }
			}
		}
	}

	private fun accept(p: SdkPackage, terms: String) {
		AlertDialog.Builder(this).setTitle(R.string.warsha_sdk_license).setMessage(terms.ifEmpty { p.licenseId })
			.setPositiveButton(R.string.warsha_sdk_accept) { _, _ -> install(p) }.setNegativeButton(R.string.warsha_cancel, null).show()
	}

	private fun install(p: SdkPackage) {
		val token = CancelToken().also { download = it }
		val wait = AlertDialog.Builder(this).setTitle(p.name).setMessage(getString(R.string.warsha_downloading, 0)).setCancelable(false)
			.setNegativeButton(R.string.warsha_cancel) { _, _ -> token.cancel() }.show()
		var last = -1
		background({
			SdkRepository(sdk).install(p, true, token) { done, total ->
				val percent = (done * 100 / total).toInt()
				if (percent != last) { last = percent; runOnUiThread { if (wait.isShowing) wait.setMessage(getString(R.string.warsha_downloading, percent)) } }
			}
		}, { wait.dismiss(); if (it !is CancelledException) explain(it) }) { wait.dismiss(); show() }
	}
}
