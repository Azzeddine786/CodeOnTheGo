package dev.warsha.engine.signing

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Reads the legacy Sun "JKS" container. Android ships no JKS provider, yet many existing upload keys
 * are .jks files, so without this they could not be imported on a phone.
 */
internal object JksReader {
	private const val MAGIC = 0xFEEDFEED.toInt()

	class Entry(val alias: String, private val protectedKey: ByteArray, val chain: List<Certificate>) {
		fun privateKey(password: CharArray): PrivateKey {
			val pkcs8 = unprotect(protectedKey, password)
			return KeyFactory.getInstance(chain.first().publicKey.algorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
		}
	}

	fun isJks(bytes: ByteArray) = bytes.size > 4 && DataInputStream(ByteArrayInputStream(bytes)).readInt() == MAGIC

	fun read(bytes: ByteArray, storePassword: CharArray): List<Entry> {
		val md = MessageDigest.getInstance("SHA-1")
		md.update(utf16(storePassword))
		md.update("Mighty Aphrodite".toByteArray(Charsets.UTF_8))
		val expected = md.digest(bytes.copyOf(bytes.size - 20))
		if (!MessageDigest.isEqual(expected, bytes.copyOfRange(bytes.size - 20, bytes.size))) throw WrongPasswordException()

		val d = DataInputStream(ByteArrayInputStream(bytes, 0, bytes.size - 20))
		d.readInt()
		val version = d.readInt()
		val factories = HashMap<String, CertificateFactory>()
		fun cert(): Certificate {
			val type = if (version == 2) d.readUTF() else "X.509"
			val buf = ByteArray(d.readInt()).also { d.readFully(it) }
			return factories.getOrPut(type) { CertificateFactory.getInstance(type) }.generateCertificate(ByteArrayInputStream(buf))
		}
		val out = ArrayList<Entry>()
		repeat(d.readInt()) {
			when (d.readInt()) {
				1 -> {
					val alias = d.readUTF()
					d.readLong()
					val key = ByteArray(d.readInt()).also { b -> d.readFully(b) }
					out.add(Entry(alias, key, List(d.readInt()) { cert() }))
				}
				2 -> { d.readUTF(); d.readLong(); cert() }
				else -> throw IllegalArgumentException("Unknown JKS entry type")
			}
		}
		return out
	}

	private fun utf16(p: CharArray): ByteArray {
		val b = ByteArray(p.size * 2)
		p.forEachIndexed { i, c -> b[2 * i] = (c.code shr 8).toByte(); b[2 * i + 1] = c.code.toByte() }
		return b
	}

	/** EncryptedPrivateKeyInfo ::= SEQ { AlgorithmIdentifier, OCTET STRING }, body = salt(20) | data | check(20). */
	private fun unprotect(der: ByteArray, password: CharArray): ByteArray {
		var p = 0
		fun header(tag: Int): Int {
			require(der[p++].toInt() and 0xFF == tag) { "Malformed protected key" }
			var len = der[p++].toInt() and 0xFF
			if (len >= 0x80) {
				var n = len and 0x7F
				len = 0
				while (n-- > 0) len = (len shl 8) or (der[p++].toInt() and 0xFF)
			}
			return len
		}
		header(0x30)
		val alg = header(0x30)
		p += alg
		val n = header(0x04)
		val body = der.copyOfRange(p, p + n)
		val pw = utf16(password)
		val data = body.copyOfRange(20, body.size - 20)
		var digest = body.copyOf(20)
		val md = MessageDigest.getInstance("SHA-1")
		var off = 0
		while (off < data.size) {
			md.update(pw)
			digest = md.digest(digest)
			var j = 0
			while (j < digest.size && off < data.size) { data[off] = (data[off].toInt() xor digest[j].toInt()).toByte(); off++; j++ }
		}
		md.update(pw)
		if (!MessageDigest.isEqual(md.digest(data), body.copyOfRange(body.size - 20, body.size))) {
			throw UnrecoverableKeyException("Wrong key password")
		}
		return data
	}
}

class WrongPasswordException : SecurityException("Wrong keystore password")
