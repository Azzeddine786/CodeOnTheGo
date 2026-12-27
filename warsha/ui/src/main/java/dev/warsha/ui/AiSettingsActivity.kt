package dev.warsha.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import dev.warsha.engine.CancelToken

class AiSettingsActivity : BaseActivity() {
	private var available: List<String> = emptyList()

	/** Saves what is typed so far; the screen is rebuilt when the provider or a model changes. */
	private var keep: () -> Unit = {}

	override fun onCreate(b: Bundle?) { super.onCreate(b); secure(); screen(getString(R.string.warsha_settings)); background({ Warsha.settings.load() }) { show() } }

	private fun name(k: ProviderKind) = k.title ?: getString(R.string.warsha_provider_compatible)

	private fun show() {
		val s = Warsha.settings
		keep()
		screen(getString(R.string.warsha_settings))
		body.heading(getString(R.string.warsha_provider))
		body.button(name(s.kind)) {
			AlertDialog.Builder(this).setItems(ProviderKind.entries.map(::name).toTypedArray()) { _, i -> keep(); keep = {}; s.kind = ProviderKind.entries[i]; available = emptyList(); show() }.show()
		}
		val url = if (s.kind == ProviderKind.COMPATIBLE) body.field(getString(R.string.warsha_base_url), s.baseUrl, PLAIN) else null
		val key = body.field(getString(R.string.warsha_api_key), type = PASSWORD, hint = if (s.hasKey()) getString(R.string.warsha_api_key_saved) else "")
		body.note(getString(R.string.warsha_api_key_note))
		body.button(getString(R.string.warsha_test_connection), primary = true) {
			url?.let { s.baseUrl = it.text.toString() }
			val typed = key.text.toString()
			key.text.clear()
			toast(getString(R.string.warsha_working))
			background({ if (typed.isNotEmpty()) s.setKey(typed); (s.provider() ?: throw IllegalStateException(getString(R.string.warsha_need_provider))).listModels(CancelToken()) }) {
				available = it
				toast(getString(R.string.warsha_connected, it.size))
				show()
			}
		}
		model(false)
		model(true)

		body.note(getString(R.string.warsha_prices), 20)
		val decimal = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
		val priceIn = body.field(getString(R.string.warsha_price_in), s.price(false)?.toString().orEmpty(), decimal)
		val priceOut = body.field(getString(R.string.warsha_price_out), s.price(true)?.toString().orEmpty(), decimal)
		val limit = body.field(getString(R.string.warsha_token_limit), s.tokenLimit.toString(), InputType.TYPE_CLASS_NUMBER)

		body.heading(getString(R.string.warsha_background))
		body.check(getString(R.string.warsha_background), s.background) { s.background = it }
		body.note(getString(R.string.warsha_background_note), 0)
		body.button(getString(R.string.warsha_battery_settings)) { startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }

		keep = {
			s.setPrice(false, priceIn.text.toString())
			s.setPrice(true, priceOut.text.toString())
			limit.text.toString().toLongOrNull()?.takeIf { it >= 10_000 }?.let { s.tokenLimit = it }
		}
		body.button(getString(R.string.warsha_save), primary = true, top = 20) {
			keep()
			toast(getString(R.string.warsha_saved))
			finish()
		}
	}

	/** Names come from the provider itself, so new models appear without an app update. */
	private fun model(economy: Boolean) {
		val s = Warsha.settings
		body.note(getString(if (economy) R.string.warsha_economy_model else R.string.warsha_main_model), 16)
		body.button(s.model(economy).ifEmpty { getString(if (economy) R.string.warsha_same_model else R.string.warsha_not_chosen) }, top = 4) {
			if (available.isEmpty()) return@button typeModel(economy)
			val rows = if (economy) listOf(getString(R.string.warsha_same_model)) + available else available
			AlertDialog.Builder(this).setItems(rows.toTypedArray()) { _, i -> s.setModel(economy, if (economy && i == 0) "" else rows[i]); show() }.show()
		}
	}

	private fun typeModel(economy: Boolean) {
		lateinit var e: EditText
		form(getString(if (economy) R.string.warsha_economy_model else R.string.warsha_main_model), getString(R.string.warsha_save), { e = field(getString(R.string.warsha_main_model), Warsha.settings.model(economy), PLAIN) }) {
			Warsha.settings.setModel(economy, e.text.toString().trim())
			show()
			null
		}
	}
}
