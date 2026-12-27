package dev.warsha.ui

import android.content.Context
import dev.warsha.engine.agents.ModelBinding
import dev.warsha.engine.agents.ModelTier
import dev.warsha.engine.ai.AiProvider
import dev.warsha.engine.ai.AnthropicProvider
import dev.warsha.engine.ai.GeminiProvider
import dev.warsha.engine.ai.OpenAiProvider

enum class ProviderKind(val title: String?, val needsKey: Boolean) {
	ANTHROPIC("Anthropic", true), OPENAI("OpenAI", true), GEMINI("Google Gemini", true), COMPATIBLE(null, false)
}

/** Everything here is per provider where it matters, so switching provider never sends one key to another. */
class Settings(context: Context) {
	// Lazy, and first touched from a worker thread: opening preferences reads the disk.
	private val prefs by lazy { context.getSharedPreferences("warsha_settings", Context.MODE_PRIVATE) }
	private val vault by lazy { Vault(context) }

	/** Worker thread. Loads everything, so later reads on the main thread come from memory. */
	fun load() { prefs.all; vault.has("") }

	var kind: ProviderKind
		get() = ProviderKind.entries.firstOrNull { it.name == prefs.getString("provider", null) } ?: ProviderKind.ANTHROPIC
		set(v) = put("provider", v.name)
	var baseUrl: String
		get() = prefs.getString("baseUrl", null) ?: DEFAULT_LOCAL
		set(v) = put("baseUrl", v.trim())
	var background: Boolean
		get() = prefs.getBoolean("background", true)
		set(v) = prefs.edit().putBoolean("background", v).apply()
	var tokenLimit: Long
		get() = prefs.getLong("tokenLimit", 400_000)
		set(v) = prefs.edit().putLong("tokenLimit", v).apply()

	/** A model served by this phone needs no network. */
	val isLocal get() = kind == ProviderKind.COMPATIBLE && Regex("://(localhost|127\\.0\\.0\\.1)[:/]").containsMatchIn(baseUrl)

	fun model(economy: Boolean) = prefs.getString("model.$kind.$economy", "")!!
	fun setModel(economy: Boolean, v: String) = put("model.$kind.$economy", v)
	fun price(output: Boolean): Double? = prefs.getString("price.$kind.$output", null)?.toDoubleOrNull()
	fun setPrice(output: Boolean, v: String) = put("price.$kind.$output", v.trim().replace(',', '.'))
	fun hasKey() = vault.has("key.$kind")
	fun setKey(v: String) = vault.put("key.$kind", v.trim())

	fun provider(): AiProvider? {
		val key = vault.get("key.$kind")
		if (kind.needsKey && key == null) return null
		return when (kind) {
			ProviderKind.ANTHROPIC -> AnthropicProvider(key!!)
			ProviderKind.OPENAI -> OpenAiProvider(key)
			ProviderKind.GEMINI -> GeminiProvider(key!!)
			ProviderKind.COMPATIBLE -> OpenAiProvider(key, baseUrl, "compatible", legacyMaxTokens = true)
		}
	}

	/** Null until a key and a main model are set. */
	fun models(): Map<ModelTier, ModelBinding>? {
		val p = provider() ?: return null
		val main = model(false).ifEmpty { return null }
		val economy = model(true).ifEmpty { main }
		// Prices are entered for the main model; a different economy model would make the estimate wrong, so it is left out.
		val priced = economy == main
		return mapOf(
			ModelTier.STANDARD to ModelBinding(p, main, price(false).takeIf { priced }, price(true).takeIf { priced }),
			ModelTier.ECONOMY to ModelBinding(p, economy, price(false).takeIf { priced }, price(true).takeIf { priced }),
		)
	}

	private fun put(key: String, v: String) = prefs.edit().putString(key, v).apply()

	private companion object {
		const val DEFAULT_LOCAL = "http://127.0.0.1:8080/v1"
	}
}
