package dev.warsha.ui

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts small secrets with an AES key that never leaves Android Keystore. */
class Vault(context: Context) {
	private val prefs = context.getSharedPreferences("warsha_vault", Context.MODE_PRIVATE)

	fun has(name: String) = prefs.contains(name)

	fun put(name: String, value: String?) {
		if (value.isNullOrEmpty()) { prefs.edit().remove(name).apply(); return }
		val c = Cipher.getInstance(TRANSFORM).apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(name.toByteArray()) }
		val body = c.doFinal(value.toByteArray(Charsets.UTF_8))
		prefs.edit().putString(name, Base64.encodeToString(c.iv + body, Base64.NO_WRAP)).apply()
	}

	fun get(name: String): String? {
		val blob = prefs.getString(name, null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
		return try {
			Cipher.getInstance(TRANSFORM).run {
				init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob, 0, IV))
				updateAAD(name.toByteArray())
				String(doFinal(blob, IV, blob.size - IV), Charsets.UTF_8)
			}
		} catch (e: GeneralSecurityException) {
			// The system can discard Keystore keys, for example after a restore. Ask for the secret again.
			prefs.edit().remove(name).apply()
			null
		}
	}

	private fun key(): SecretKey {
		val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
		(ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
		return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
			init(
				KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
					.setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build(),
			)
		}.generateKey()
	}

	private companion object {
		const val ALIAS = "warsha-vault"
		const val TRANSFORM = "AES/GCM/NoPadding"
		const val IV = 12
	}
}
