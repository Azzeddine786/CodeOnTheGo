package dev.warsha.ui

import android.os.Bundle
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import dev.warsha.engine.signing.ArtifactSigner
import dev.warsha.engine.signing.CertificateInfo
import dev.warsha.engine.signing.DistinguishedName
import dev.warsha.engine.signing.KeystoreBackup
import dev.warsha.engine.signing.KeystoreManager
import dev.warsha.engine.writeAtomically
import java.io.File
import java.text.DateFormat

class SigningActivity : KeyActivity() {
	private val dir by lazy { Keys.dir(this) }

	override fun onCreate(b: Bundle?) { super.onCreate(b); screen(getString(R.string.warsha_signing)); show() }

	private fun show() = background({ Keys.list(this) }, done = ::show)

	private fun show(keys: List<File>) {
		screen(getString(R.string.warsha_signing))
		if (keys.isEmpty()) body.note(getString(R.string.warsha_keys_empty))
		for (k in keys) body.card {
			text(k.name, bold = true)
			button(getString(R.string.warsha_sign_file), primary = true) { sign(k) }
			button(getString(R.string.warsha_show_certificate)) { certificate(k) }
			button(getString(R.string.warsha_backup_key)) { backup(k) }
			button(getString(R.string.warsha_delete_key)) {
				AlertDialog.Builder(this@SigningActivity).setMessage(getString(R.string.warsha_delete_key_confirm, k.name))
					.setPositiveButton(R.string.warsha_delete_key) { _, _ -> background({ k.delete() }) { show() } }.setNegativeButton(R.string.warsha_cancel, null).show()
			}
		}
		body.button(getString(R.string.warsha_create_key), top = 20) { create() }
		body.button(getString(R.string.warsha_import_key)) { pick(::import) }
	}

	private fun create() {
		lateinit var file: EditText; lateinit var alias: EditText; lateinit var name: EditText
		lateinit var country: EditText; lateinit var p1: EditText; lateinit var p2: EditText
		form(getString(R.string.warsha_create_key), getString(R.string.warsha_create_key), {
			file = field(getString(R.string.warsha_key_file_name), "upload", PLAIN)
			alias = field(getString(R.string.warsha_key_alias), "upload", PLAIN)
			name = field(getString(R.string.warsha_your_name))
			country = field(getString(R.string.warsha_country), type = PLAIN)
			p1 = field(getString(R.string.warsha_store_password), type = PASSWORD)
			p2 = field(getString(R.string.warsha_repeat_password), type = PASSWORD)
			note(getString(R.string.warsha_password_note), 10)
		}) {
			val pw = p1.chars()
			val target = File(dir, file.text.toString().trim().replace(Regex("[^\\p{L}\\p{N}._-]"), "_").ifEmpty { "upload" } + ".p12")
			if (!pw.contentEquals(p2.chars())) return@form getString(R.string.warsha_passwords_differ)
			val dn = DistinguishedName(name.text.toString().trim(), country = country.text.toString().trim())
			val a = alias.text.toString().trim()
			toast(getString(R.string.warsha_working))
			background({ KeystoreManager.create(target, a, pw, dn).also { pw.fill('\u0000') } }) { show(); showCertificates(listOf(it)) }
			null
		}
	}

	private fun import(u: android.net.Uri) = background({ displayName(u) to contentResolver.openInputStream(u)!!.use { it.readBytes() } }) { (name, bytes) ->
		if (name.endsWith(".wkb")) return@background restore(bytes)
		askPassword(getString(R.string.warsha_import_key), withKeyPassword = true) { store, key ->
			background({
				// Verify that the file opens and every key is usable before keeping it.
				val list = KeystoreManager.list(bytes, store)
				require(list.isNotEmpty()) { "The keystore holds no signing key" }
				list.forEach { KeystoreManager.loadKey(bytes, store, it.alias, key) }
				keep(name, bytes)
				list
			}) { show(); showCertificates(it) }
		}
	}

	private fun restore(bytes: ByteArray) = askPassword(getString(R.string.warsha_import_key), label = R.string.warsha_backup_password) { pw, _ ->
		background({ KeystoreBackup.import(bytes, pw).let { (n, b) -> keep(n, b) } }) { show(); toast(getString(R.string.warsha_saved)) }
	}

	private fun keep(name: String, bytes: ByteArray) {
		val safe = File(name).name
		val target = generateSequence(1) { it + 1 }.map { File(dir, if (it == 1) safe else "$it-$safe") }.first { !it.exists() }
		target.writeAtomically(bytes)
	}

	private fun certificate(k: File) = askPassword(k.name) { pw, _ -> background({ KeystoreManager.list(k.readBytes(), pw) }) { showCertificates(it) } }

	private fun showCertificates(list: List<CertificateInfo>) {
		val f = DateFormat.getDateInstance()
		val text = list.joinToString("\n\n") { "${it.alias}\n${it.subject}\n${f.format(it.notBefore)} \u2013 ${f.format(it.notAfter)}\n\nSHA-1\n${it.sha1}\n\nSHA-256\n${it.sha256}" }
		AlertDialog.Builder(this).setTitle(R.string.warsha_show_certificate).setMessage(text).setPositiveButton(R.string.warsha_copy) { _, _ -> copy(text) }.setNegativeButton(R.string.warsha_close, null).show()
	}

	private fun backup(k: File) {
		lateinit var pw: EditText
		form(getString(R.string.warsha_backup_key), getString(R.string.warsha_save), { pw = field(getString(R.string.warsha_backup_password), type = PASSWORD) }) {
			val secret = pw.chars()
			if (secret.size < 10) return@form getString(R.string.warsha_backup_password)
			saveAs("${k.nameWithoutExtension}.wkb") { u ->
				background({
					val tmp = File(cacheDir, "backup.wkb").apply { writeBytes(KeystoreBackup.export(k.name, k.readBytes(), secret)) }
					try { copyOut(tmp, u) } finally { tmp.delete(); secret.fill('\u0000') }
				}) { toast(getString(R.string.warsha_saved)) }
			}
			null
		}
	}

	private fun sign(k: File) = pick { u ->
		unlock(k) { alias, key ->
			toast(getString(R.string.warsha_working))
			background({
				val input = copyIn(u)
				val out = File(cacheDir, "${input.nameWithoutExtension.removeSuffix("-unsigned")}-signed.${input.extension.lowercase()}").apply { delete() }
				val report = ArtifactSigner.sign(input, out, key, alias)
				input.delete()
				out to report
			}) { (out, report) ->
				toast(getString(R.string.warsha_signed_ok, report.schemes.joinToString()))
				saveAs(out.name) { target -> background({ copyOut(out, target); out.delete() }) { toast(getString(R.string.warsha_saved)) } }
			}
		}
	}
}
