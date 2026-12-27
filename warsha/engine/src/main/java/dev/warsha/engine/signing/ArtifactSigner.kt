package dev.warsha.engine.signing

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import dev.warsha.engine.artifact.ArtifactType
import java.io.File
import java.io.InputStream
import java.security.cert.X509Certificate
import java.util.jar.JarFile

data class SignatureReport(
	val signed: Boolean,
	val valid: Boolean,
	val schemes: List<String>,
	val certificates: List<CertificateInfo>,
	val problems: List<String>,
)

/** Signs and verifies with Google's apksig, the library behind `apksigner`. */
object ArtifactSigner {
	fun sign(input: File, output: File, key: SigningKey, signerName: String, minSdk: Int? = null): SignatureReport {
		require(input.canonicalFile != output.canonicalFile) { "Output must differ from input" }
		val type = ArtifactType.detect(input)
		val config = ApkSigner.SignerConfig.Builder(v1Name(signerName), key.privateKey, key.chain).build()
		val b = ApkSigner.Builder(listOf(config)).setInputApk(input).setOutputApk(output).setCreatedBy("Warsha")
		if (type == ArtifactType.AAB) {
			// Google Play reads the JAR signature of a bundle; APK schemes v2+ do not apply to it.
			b.setMinSdkVersion(24).setV1SigningEnabled(true).setV2SigningEnabled(false).setV3SigningEnabled(false)
		} else {
			b.setV1SigningEnabled(true).setV2SigningEnabled(true).setV3SigningEnabled(true)
			minSdk?.let { b.setMinSdkVersion(it) }
		}
		try {
			b.build().sign()
		} catch (e: Exception) {
			output.delete()
			throw e
		}
		val report = verify(output)
		if (!report.valid) {
			output.delete()
			throw IllegalStateException("Signature did not verify: ${report.problems}")
		}
		return report
	}

	fun verify(file: File): SignatureReport =
		if (ArtifactType.detect(file) == ArtifactType.AAB) verifyJar(file) else verifyApk(file)

	private fun verifyApk(file: File): SignatureReport {
		val r = ApkVerifier.Builder(file).build().verify()
		val schemes = buildList {
			if (r.isVerifiedUsingV1Scheme) add("v1")
			if (r.isVerifiedUsingV2Scheme) add("v2")
			if (r.isVerifiedUsingV3Scheme) add("v3")
		}
		val problems = r.allErrors.map { it.toString() }
		val missing = !r.isVerified && r.signerCertificates.isEmpty() && r.v1SchemeSigners.isEmpty() &&
			r.v2SchemeSigners.isEmpty() && r.v3SchemeSigners.isEmpty()
		return SignatureReport(!missing, r.isVerified, schemes, r.signerCertificates.map { CertificateInfo.of("", it) }, problems)
	}

	private fun verifyJar(file: File): SignatureReport {
		val signers = LinkedHashSet<X509Certificate>()
		val unsigned = ArrayList<String>()
		try {
			JarFile(file, true).use { jar ->
				val buf = ByteArray(1 shl 16)
				for (e in jar.entries()) {
					if (e.isDirectory || isSignatureFile(e.name)) continue
					// Digests are only checked while the entry is read to the end.
					jar.getInputStream(e).use { s: InputStream -> while (s.read(buf) >= 0) Unit }
					val c = e.codeSigners
					if (c.isNullOrEmpty()) unsigned.add(e.name)
					else c.forEach { signers.add(it.signerCertPath.certificates.first() as X509Certificate) }
				}
			}
		} catch (e: SecurityException) {
			return SignatureReport(true, false, emptyList(), emptyList(), listOf(e.message ?: "Digest mismatch"))
		}
		if (signers.isEmpty()) return SignatureReport(false, false, emptyList(), emptyList(), listOf("Bundle is not signed"))
		val problems = unsigned.take(5).map { "Not covered by the signature: $it" }
		return SignatureReport(true, problems.isEmpty(), listOf("jar"), signers.map { CertificateInfo.of("", it) }, problems)
	}

	private fun isSignatureFile(name: String): Boolean {
		val n = name.uppercase()
		return n == "META-INF/MANIFEST.MF" ||
			n.startsWith("META-INF/") && n.count { it == '/' } == 1 && Regex(".*\\.(SF|RSA|DSA|EC)$").matches(n)
	}

	/** JAR signature file names allow only A-Z, 0-9, '-' and '_', up to 8 characters. */
	private fun v1Name(s: String) =
		s.uppercase().replace(Regex("[^A-Z0-9_-]"), "_").take(8).ifEmpty { "CERT" }
}
