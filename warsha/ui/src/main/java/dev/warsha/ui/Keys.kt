package dev.warsha.ui

import android.content.Context
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import dev.warsha.engine.signing.KeystoreManager
import dev.warsha.engine.signing.SigningKey
import java.io.File

/** Keystores live in private app storage. Their passwords are asked for each time and never stored. */
internal object Keys {
	fun dir(c: Context) = File(c.filesDir, "warsha/keys").apply { mkdirs() }
	fun list(c: Context): List<File> = dir(c).listFiles().orEmpty().sortedBy { it.name }

	/** Opens the only alias, or the first one: upload keystores hold a single key in practice. */
	fun open(keystore: File, store: CharArray, key: CharArray): Pair<String, SigningKey> {
		val bytes = keystore.readBytes()
		val alias = KeystoreManager.list(bytes, store).firstOrNull()?.alias ?: throw IllegalArgumentException("The keystore holds no signing key")
		return alias to KeystoreManager.loadKey(bytes, store, alias, key)
	}
}

/** Screens that need a signing key. */
abstract class KeyActivity : BaseActivity() {
	override fun onCreate(b: android.os.Bundle?) { super.onCreate(b); secure() }

	/** Picks a keystore and opens it right away, so a wrong password shows before a long build and not after it. */
	protected fun chooseKey(done: (alias: String, key: SigningKey) -> Unit) = background({ Keys.list(this) }) { all ->
		when (all.size) {
			0 -> toast(getString(R.string.warsha_no_key))
			1 -> unlock(all[0], done)
			else -> AlertDialog.Builder(this).setTitle(R.string.warsha_choose_key).setItems(all.map { it.name }.toTypedArray()) { _, i -> unlock(all[i], done) }.show()
		}
	}

	protected fun unlock(keystore: File, done: (alias: String, key: SigningKey) -> Unit) = askPassword(keystore.name, withKeyPassword = true) { store, key ->
		background({ try { Keys.open(keystore, store, key) } finally { store.fill('\u0000'); key.fill('\u0000') } }) { (alias, k) -> done(alias, k) }
	}

	protected fun askPassword(title: String, withKeyPassword: Boolean = false, label: Int = R.string.warsha_store_password, done: (store: CharArray, key: CharArray) -> Unit) {
		lateinit var p: EditText
		var k: EditText? = null
		form(title, getString(R.string.warsha_ok), {
			p = field(getString(label), type = PASSWORD)
			if (withKeyPassword) k = field(getString(R.string.warsha_key_password), type = PASSWORD)
		}) {
			val store = p.chars()
			done(store, k?.chars()?.takeIf { it.isNotEmpty() } ?: store.copyOf())
			null
		}
	}
}
