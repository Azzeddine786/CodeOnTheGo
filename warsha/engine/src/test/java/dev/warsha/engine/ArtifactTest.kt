package dev.warsha.engine

import dev.warsha.engine.artifact.ArtifactInspector
import dev.warsha.engine.artifact.ArtifactType
import dev.warsha.engine.artifact.SigningStatus
import dev.warsha.engine.release.CheckStatus
import dev.warsha.engine.release.ReleaseAudit
import dev.warsha.engine.signing.ArtifactSigner
import dev.warsha.engine.signing.DistinguishedName
import dev.warsha.engine.signing.KeystoreBackup
import dev.warsha.engine.signing.KeystoreManager
import dev.warsha.engine.signing.WrongPasswordException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ArtifactTest {
	private val dir = tempDir()
	private val password = "correct horse".toCharArray()
	private val jdkBin = File(System.getProperty("java.home"), "bin")

	private fun jdk(tool: String, vararg args: String): Pair<Int, String> {
		val exe = File(jdkBin, tool)
		assumeTrue("$tool not available", exe.canExecute())
		val p = ProcessBuilder(listOf(exe.path) + args).redirectErrorStream(true).start()
		return p.inputStream.bufferedReader().readText().let { p.waitFor() to it }
	}

	private fun key(alias: String = "upload", cn: String = "Test Dev") = File(dir, "$alias.p12").let {
		KeystoreManager.create(it, alias, password, DistinguishedName(cn, "Warsha", country = "ma"), keySize = 2048)
		KeystoreManager.loadKey(it.readBytes(), password, alias)
	}

	private fun sampleApk() = File(dir, "sample.apk").apply { writeBytes(ArtifactTest::class.java.getResourceAsStream("/sample-unsigned.apk")!!.readBytes()) }

	@Test fun createdKeystoreIsReadableByKeytool() {
		val f = File(dir, "mine.p12")
		val info = KeystoreManager.create(f, "upload", password, DistinguishedName("عز الدين", "Studio", country = "ma"), keySize = 2048)
		val (code, out) = jdk("keytool", "-list", "-v", "-keystore", f.path, "-storepass", String(password))
		assertEquals(out, 0, code)
		assertTrue(out, info.sha256 in out && info.sha1 in out)
		assertTrue(info.subject, "عز الدين" in info.subject && "C=MA" in info.subject)
		assertEquals(info, KeystoreManager.list(f.readBytes(), password).single())
		expect<WrongPasswordException> { KeystoreManager.list(f.readBytes(), "wrong password".toCharArray()) }
		expect<IllegalArgumentException> { KeystoreManager.list("not a keystore".toByteArray(), password) }
		expect<IllegalArgumentException> { KeystoreManager.create(f, "upload", password, DistinguishedName("X")) }
	}

	@Test fun legacyJksFromKeytoolIsImported() {
		val f = File(dir, "old.jks")
		val (code, out) = jdk(
			"keytool", "-genkeypair", "-storetype", "JKS", "-keystore", f.path, "-storepass", "store-pass", "-keypass", "other-key-pass",
			"-alias", "MyKey", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=Old App, C=MA", "-validity", "10000",
		)
		assertEquals(out, 0, code)
		val store = "store-pass".toCharArray()
		val keyPass = "other-key-pass".toCharArray()
		assertEquals("CN=Old App,C=MA", KeystoreManager.list(f.readBytes(), store).single().subject)
		expect<WrongPasswordException> { KeystoreManager.list(f.readBytes(), "nope".toCharArray()) }
		expect<java.security.UnrecoverableKeyException> { KeystoreManager.loadKey(f.readBytes(), store, "mykey", store) }
		val p12 = KeystoreManager.toPkcs12(f.readBytes(), store, "mykey", keyPass, password)
		assertEquals(KeystoreManager.list(f.readBytes(), store).single().sha256, KeystoreManager.list(p12, password).single().sha256)
		val signed = File(dir, "jks-signed.apk")
		assertTrue(ArtifactSigner.sign(sampleApk(), signed, KeystoreManager.loadKey(p12, password, "mykey"), "mykey").valid)
	}

	@Test fun backupRoundTripAndTamper() {
		val data = ByteArray(3000) { it.toByte() }
		val pw = "a long backup password".toCharArray()
		val b = KeystoreBackup.export("upload.p12", data, pw, iterations = 10_000)
		val (name, back) = KeystoreBackup.import(b, pw)
		assertEquals("upload.p12", name)
		assertArrayEquals(data, back)
		expect<WrongPasswordException> { KeystoreBackup.import(b, "another password".toCharArray()) }
		for (i in listOf(10, 30, b.size - 1)) expect<WrongPasswordException> { KeystoreBackup.import(b.clone().also { it[i] = (it[i].toInt() xor 1).toByte() }, pw) }
	}

	@Test fun apkGoesFromUnsignedToSigned() {
		val apk = sampleApk()
		val before = ArtifactInspector.inspect(apk)
		assertEquals(SigningStatus.UNSIGNED, before.signingStatus)
		assertFalse("an unsigned APK must not be offered for install", before.installable)
		assertEquals("android.appsecurity.cts.tinyapp", before.packageName)

		val out = File(dir, "signed.apk")
		val report = ArtifactSigner.sign(apk, out, key(), "upload")
		assertTrue(report.schemes.toString(), report.schemes.containsAll(listOf("v2", "v3")))
		val after = ArtifactInspector.inspect(out)
		assertEquals(SigningStatus.SIGNED, after.signingStatus)
		assertTrue(after.installable)

		val bytes = out.readBytes()
		val at = bytes.indexOfSequence("dex\n".toByteArray())
		bytes[at + 40] = (bytes[at + 40].toInt() xor 1).toByte()
		val bad = File(dir, "tampered.apk").apply { writeBytes(bytes) }
		assertEquals(SigningStatus.INVALID, ArtifactInspector.inspect(bad).signingStatus)

		ArtifactSigner.sign(apk, File(dir, "debug.apk"), key("androiddebugkey", "Android Debug"), "debug")
		assertEquals(SigningStatus.DEBUG_SIGNED, ArtifactInspector.inspect(File(dir, "debug.apk")).signingStatus)
	}

	@Test fun bundleIsSignedVerifiedAndAudited() {
		val aab = File(dir, "app-release.aab")
		writeZip(aab, mapOf("BundleConfig.pb" to byteArrayOf(10, 0), "base/manifest/AndroidManifest.xml" to protoManifest(targetSdk = 36), "base/dex/classes.dex" to ByteArray(5000) { 7 }, "base/lib/arm64-v8a/libx.so" to elf(0x4000)))
		val info = ArtifactInspector.inspect(aab)
		assertEquals(ArtifactType.AAB, info.type)
		assertEquals(listOf("com.example.app", "1.2", 7L, 24, 36), listOf(info.packageName, info.versionName, info.versionCode, info.minSdk, info.targetSdk))
		assertEquals(SigningStatus.UNSIGNED, info.signingStatus)
		val unsignedAudit = ReleaseAudit.run(info, lastPublishedVersionCode = 6)
		assertEquals(CheckStatus.FAILED, unsignedAudit.checks.first { it.id == "signature" }.status)

		val out = File(dir, "signed.aab")
		ArtifactSigner.sign(aab, out, key(), "my upload key!")
		val (code, text) = jdk("jarsigner", "-verify", "-strict", out.path)
		assertTrue(text, "jar verified" in text && code and 1 == 0)

		val signed = ArtifactInspector.inspect(out)
		assertFalse(signed.installable)
		val audit = ReleaseAudit.run(signed, lastPublishedVersionCode = 6)
		assertEquals(emptyList<Any>(), audit.of(CheckStatus.FAILED))
		assertFalse("unconfirmed items must block readiness", audit.ready)
		assertTrue(ReleaseAudit.run(signed, lastPublishedVersionCode = 6, confirmed = ReleaseAudit.MANUAL_CHECKS.keys).ready)
		assertFalse(ReleaseAudit.run(signed, lastPublishedVersionCode = 7, confirmed = ReleaseAudit.MANUAL_CHECKS.keys).ready)

		val extra = File(dir, "extra.aab")
		ZipFile(out).use { z ->
			writeZip(extra, z.entries().toList().associate { it.name to z.getInputStream(it).readBytes() } + ("base/assets/added.txt" to "x".toByteArray()))
		}
		assertEquals(SigningStatus.INVALID, ArtifactInspector.inspect(extra).signingStatus)
		val changed = File(dir, "changed.aab")
		ZipFile(out).use { z -> writeZip(changed, z.entries().toList().associate { it.name to z.getInputStream(it).readBytes().let { b -> if (it.name.endsWith(".dex")) ByteArray(5000) { 8 } else b } }) }
		assertEquals(SigningStatus.INVALID, ArtifactInspector.inspect(changed).signingStatus)
	}

	@Test fun auditCatchesBlockingProblems() {
		val aab = File(dir, "bad.aab")
		writeZip(aab, mapOf("BundleConfig.pb" to byteArrayOf(10, 0), "base/manifest/AndroidManifest.xml" to protoManifest(targetSdk = 34, debuggable = true, explicitExported = false), "base/lib/armeabi-v7a/liba.so" to elf(0x1000, is64 = false), "feature/lib/x86_64/libb.so" to elf(0x1000)))
		val r = ReleaseAudit.run(ArtifactInspector.inspect(aab))
		val failed = r.of(CheckStatus.FAILED).map { it.id }.toSet()
		assertEquals(setOf("signature", "debuggable", "target-sdk", "64-bit", "16kb-pages", "exported", "foreground-service"), failed)
		assertTrue("version-code" in r.of(CheckStatus.UNVERIFIED).map { it.id })
		assertTrue("NOT READY" in r.toMarkdown())
	}

	@Test fun nativeLibraryAlignmentInApk() {
		val apk = File(dir, "native.apk")
		val manifest = ZipFile(sampleApk()).use { z -> z.getInputStream(z.getEntry("AndroidManifest.xml")).readBytes() }
		writeZip(apk, mapOf("AndroidManifest.xml" to manifest, "lib/arm64-v8a/libok.so" to elf(0x4000), "lib/arm64-v8a/libold.so" to elf(0x1000)), stored = setOf("lib/arm64-v8a/libok.so"))
		val libs = ArtifactInspector.inspect(apk).nativeLibs.associateBy { it.path.substringAfterLast('/') }
		assertEquals(0x4000L, libs.getValue("libok.so").loadAlignment)
		assertEquals("stored but not on a 16 KB boundary", false, libs.getValue("libok.so").zipAligned16k)
		assertEquals(null, libs.getValue("libold.so").zipAligned16k)
		assertFalse(libs.getValue("libold.so").supports16k)
	}

	// ---- builders ----

	private fun ByteArray.indexOfSequence(s: ByteArray) = (0..size - s.size).first { i -> s.indices.all { this[i + it] == s[it] } }

	private fun writeZip(f: File, entries: Map<String, ByteArray>, stored: Set<String> = emptySet()) = ZipOutputStream(f.outputStream()).use { z ->
		for ((n, b) in entries) {
			z.putNextEntry(ZipEntry(n).apply { if (n in stored) { method = ZipEntry.STORED; size = b.size.toLong(); crc = CRC32().also { it.update(b) }.value } })
			z.write(b)
			z.closeEntry()
		}
	}

	private fun elf(align: Long, is64: Boolean = true): ByteArray {
		val b = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN)
		b.put(0, 0x7F).put(1, 'E'.code.toByte()).put(2, 'L'.code.toByte()).put(3, 'F'.code.toByte()).put(4, if (is64) 2 else 1)
		if (is64) { b.putLong(32, 64).putShort(54, 56).putShort(56, 1).putInt(64, 1).putLong(64 + 48, align) }
		else { b.putInt(28, 52).putShort(42, 32).putShort(44, 1).putInt(52, 1).putInt(52 + 28, align.toInt()) }
		return b.array()
	}

	/** Encodes aapt.pb.XmlNode by field number, following Resources.proto. */
	private fun protoManifest(targetSdk: Int, debuggable: Boolean = false, explicitExported: Boolean = true): ByteArray {
		fun varint(o: ByteArrayOutputStream, v: Int) { var x = v; while (x > 0x7F) { o.write(x and 0x7F or 0x80); x = x ushr 7 }; o.write(x) }
		fun field(n: Int, b: ByteArray) = ByteArrayOutputStream().also { varint(it, n shl 3 or 2); varint(it, b.size); it.write(b) }.toByteArray()
		fun attr(k: String, v: String) = field(4, field(1, "http://schemas.android.com/apk/res/android".toByteArray()) + field(2, k.toByteArray()) + field(3, v.toByteArray()) + byteArrayOf(40, 9))
		fun el(name: String, attrs: Map<String, String>, vararg kids: ByteArray): ByteArray =
			field(1, field(3, name.toByteArray()) + attrs.map { attr(it.key, it.value) }.fold(ByteArray(0)) { a, b -> a + b } + kids.map { field(5, it) }.fold(ByteArray(0)) { a, b -> a + b })
		val activity = mapOf("name" to ".Main") + if (explicitExported) mapOf("exported" to "true") else emptyMap()
		return el(
			"manifest", mapOf("package" to "com.example.app", "versionCode" to "7", "versionName" to "1.2"),
			el("uses-sdk", mapOf("minSdkVersion" to "24", "targetSdkVersion" to "$targetSdk")),
			el("uses-permission", mapOf("name" to "android.permission.FOREGROUND_SERVICE")),
			el("application", mapOf("allowBackup" to "false", "debuggable" to "$debuggable"),
				el("activity", activity, el("intent-filter", emptyMap())),
				el("service", mapOf("name" to ".Play", "exported" to "false") + if (explicitExported) mapOf("foregroundServiceType" to "mediaPlayback") else emptyMap())),
		)
	}
}
