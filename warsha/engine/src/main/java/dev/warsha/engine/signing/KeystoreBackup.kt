package dev.warsha.engine.signing

import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-encrypted keystore export: PBKDF2-HMAC-SHA256 + AES-256-GCM.
 * Layout: "WKB1" | iterations(4) | salt(16) | iv(12) | nameLen(2) + name + keystore, encrypted. The header is authenticated.
 */
object KeystoreBackup {
	private val MAGIC = "WKB1".toByteArray(Charsets.US_ASCII)
	private const val ITERATIONS = 600_000

	fun export(fileName: String, keystore: ByteArray, password: CharArray, iterations: Int = ITERATIONS): ByteArray {
		require(password.size >= 10) { "Backup password needs at least 10 characters" }
		val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
		val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
		val header = ByteBuffer.allocate(36).put(MAGIC).putInt(iterations).put(salt).put(iv).array()
		val name = fileName.toByteArray(Charsets.UTF_8)
		val plain = ByteBuffer.allocate(2 + name.size + keystore.size).putShort(name.size.toShort()).put(name).put(keystore).array()
		val c = cipher(Cipher.ENCRYPT_MODE, password, salt, iterations, iv, header)
		return header + c.doFinal(plain).also { plain.fill(0) }
	}

	/** @return original file name and keystore bytes. */
	fun import(backup: ByteArray, password: CharArray): Pair<String, ByteArray> {
		require(backup.size > 36 + 16 && backup.copyOf(4).contentEquals(MAGIC)) { "Not a Warsha keystore backup" }
		val b = ByteBuffer.wrap(backup, 4, 32)
		val iterations = b.int
		require(iterations in 10_000..10_000_000) { "Corrupt backup header" }
		val salt = ByteArray(16).also { b.get(it) }
		val iv = ByteArray(12).also { b.get(it) }
		val plain = try {
			cipher(Cipher.DECRYPT_MODE, password, salt, iterations, iv, backup.copyOf(36)).doFinal(backup, 36, backup.size - 36)
		} catch (e: GeneralSecurityException) {
			throw WrongPasswordException()
		}
		val p = ByteBuffer.wrap(plain)
		val name = ByteArray(p.short.toInt()).also { p.get(it) }
		return String(name, Charsets.UTF_8) to ByteArray(p.remaining()).also { p.get(it) }
	}

	private fun cipher(mode: Int, pw: CharArray, salt: ByteArray, iter: Int, iv: ByteArray, aad: ByteArray): Cipher {
		val spec = PBEKeySpec(pw, salt, iter, 256)
		val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
		spec.clearPassword()
		return Cipher.getInstance("AES/GCM/NoPadding").apply {
			init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
			updateAAD(aad)
		}
	}
}
