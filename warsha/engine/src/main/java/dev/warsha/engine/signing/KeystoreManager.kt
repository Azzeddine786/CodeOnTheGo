package dev.warsha.engine.signing

import dev.warsha.engine.toHex
import dev.warsha.engine.writeAtomically
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

data class DistinguishedName(
	val commonName: String,
	val organization: String = "",
	val organizationalUnit: String = "",
	val locality: String = "",
	val state: String = "",
	val country: String = "",
)

data class CertificateInfo(
	val alias: String,
	val subject: String,
	val issuer: String,
	val notBefore: Date,
	val notAfter: Date,
	val keyAlgorithm: String,
	val sha1: String,
	val sha256: String,
) {
	val isDebugCertificate: Boolean get() = subject.contains("CN=Android Debug", ignoreCase = true)

	companion object {
		fun of(alias: String, c: X509Certificate) = CertificateInfo(
			alias, c.subjectX500Principal.name, c.issuerX500Principal.name, c.notBefore, c.notAfter, c.publicKey.algorithm,
			MessageDigest.getInstance("SHA-1").digest(c.encoded).toHex(":"),
			MessageDigest.getInstance("SHA-256").digest(c.encoded).toHex(":"),
		)
	}
}

class SigningKey(val privateKey: PrivateKey, val chain: List<X509Certificate>)

/**
 * Creates and reads signing keystores. Passwords come in as CharArray and are never logged, persisted
 * or handed to Gradle: release artifacts are built unsigned and signed by [ArtifactSigner].
 */
object KeystoreManager {
	/** Google Play requires validity past 22 October 2033; 30 years is well beyond that. */
	fun create(
		file: File,
		alias: String,
		password: CharArray,
		name: DistinguishedName,
		validityYears: Int = 30,
		keySize: Int = 4096,
		now: Date = Date(),
	): CertificateInfo {
		require(!file.exists()) { "Keystore already exists: ${file.name}" }
		require(alias.isNotBlank()) { "Alias is required" }
		require(password.size >= 6) { "Password needs at least 6 characters" }
		require(name.commonName.isNotBlank()) { "Common name is required" }
		require(name.country.isEmpty() || name.country.matches(Regex("[A-Za-z]{2}"))) { "Country must be a two-letter code" }
		require(validityYears in 1..100 && keySize in 2048..8192)

		val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(keySize, SecureRandom()) }.generateKeyPair()
		val notAfter = Date(now.time + validityYears * 365L * 24 * 3600 * 1000)
		val dn = encodeName(name)
		val sigAlg = Der.seq(Der.oid("1.2.840.113549.1.1.11"), Der.NULL)
		// version is omitted: v1 is correct for a certificate that carries no extensions.
		val tbs = Der.seq(
			Der.int(BigInteger(127, SecureRandom()).add(BigInteger.ONE)),
			sigAlg, dn, Der.seq(Der.time(now), Der.time(notAfter)), dn, pair.public.encoded,
		)
		val sig = Signature.getInstance("SHA256withRSA").run { initSign(pair.private); update(tbs); sign() }
		val cert = CertificateFactory.getInstance("X.509")
			.generateCertificate(ByteArrayInputStream(Der.seq(tbs, sigAlg, Der.bits(sig)))) as X509Certificate
		cert.verify(pair.public)

		val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
		ks.setKeyEntry(alias, pair.private, password, arrayOf(cert))
		file.writeAtomically(ByteArrayOutputStream().also { ks.store(it, password) }.toByteArray())
		return CertificateInfo.of(alias, cert)
	}

	fun list(bytes: ByteArray, storePassword: CharArray): List<CertificateInfo> {
		if (JksReader.isJks(bytes)) {
			return JksReader.read(bytes, storePassword).map { CertificateInfo.of(it.alias, it.chain.first() as X509Certificate) }
		}
		val ks = loadPkcs12(bytes, storePassword)
		return ks.aliases().toList().filter { ks.isKeyEntry(it) }.map { CertificateInfo.of(it, ks.getCertificate(it) as X509Certificate) }
	}

	fun loadKey(bytes: ByteArray, storePassword: CharArray, alias: String, keyPassword: CharArray = storePassword): SigningKey {
		if (JksReader.isJks(bytes)) {
			val e = JksReader.read(bytes, storePassword).firstOrNull { it.alias.equals(alias, true) }
				?: throw IllegalArgumentException("No key named '$alias'")
			return SigningKey(e.privateKey(keyPassword), e.chain.map { it as X509Certificate })
		}
		val ks = loadPkcs12(bytes, storePassword)
		val key = ks.getKey(alias, keyPassword) as? PrivateKey ?: throw IllegalArgumentException("No key named '$alias'")
		return SigningKey(key, ks.getCertificateChain(alias).map { it as X509Certificate })
	}

	/** Converts a legacy JKS file to PKCS12, the format Android can open natively. */
	fun toPkcs12(bytes: ByteArray, storePassword: CharArray, alias: String, keyPassword: CharArray, newPassword: CharArray): ByteArray {
		val k = loadKey(bytes, storePassword, alias, keyPassword)
		val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
		ks.setKeyEntry(alias, k.privateKey, newPassword, k.chain.toTypedArray())
		return ByteArrayOutputStream().also { ks.store(it, newPassword) }.toByteArray()
	}

	private fun loadPkcs12(bytes: ByteArray, password: CharArray): KeyStore = try {
		KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(bytes), password) }
	} catch (e: IOException) {
		// Providers report a wrong password as an IOException; keep malformed files distinguishable.
		val text = generateSequence<Throwable>(e) { it.cause }.joinToString(" ") { "${it.javaClass.simpleName} ${it.message}" }
		if ("NoSuchAlgorithm" in text) {
			// Seen with files from JDK 16+ on some Android versions; calling it a wrong password would mislead.
			throw IllegalArgumentException(
				"This phone cannot read the encryption of this keystore. Convert it once with: keytool -importkeystore " +
					"-srckeystore old.p12 -destkeystore new.p12 -deststoretype pkcs12 -J-Dkeystore.pkcs12.legacy", e,
			)
		}
		if (Regex("password|mac|UnrecoverableKey", RegexOption.IGNORE_CASE).containsMatchIn(text)) throw WrongPasswordException()
		throw IllegalArgumentException("Not a PKCS12 or JKS keystore", e)
	}

	private fun encodeName(n: DistinguishedName): ByteArray {
		val parts = listOf(
			"2.5.4.6" to n.country.uppercase(), "2.5.4.8" to n.state, "2.5.4.7" to n.locality,
			"2.5.4.10" to n.organization, "2.5.4.11" to n.organizationalUnit, "2.5.4.3" to n.commonName,
		).filter { it.second.isNotBlank() }
		return Der.seq(*parts.map { (oid, v) ->
			Der.set(Der.seq(Der.oid(oid), if (oid == "2.5.4.6") Der.printable(v) else Der.utf8(v.trim())))
		}.toTypedArray())
	}
}
