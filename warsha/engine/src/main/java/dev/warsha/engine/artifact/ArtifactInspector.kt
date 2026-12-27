package dev.warsha.engine.artifact

import dev.warsha.engine.signing.ArtifactSigner
import dev.warsha.engine.signing.SignatureReport
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

enum class ArtifactType {
	APK, AAB;

	companion object {
		fun detect(file: File): ArtifactType = ZipFile(file).use { z ->
			when {
				z.getEntry("BundleConfig.pb") != null || z.getEntry("base/manifest/AndroidManifest.xml") != null -> AAB
				z.getEntry("AndroidManifest.xml") != null -> APK
				else -> throw IllegalArgumentException("${file.name} is neither an APK nor an app bundle")
			}
		}
	}
}

enum class SigningStatus { UNSIGNED, DEBUG_SIGNED, SIGNED, INVALID }

data class Component(
	val kind: String,
	val name: String,
	val exported: Boolean?,
	val hasIntentFilter: Boolean,
	val permission: String?,
	val foregroundServiceType: String?,
)

/** @property loadAlignment smallest PT_LOAD alignment in the ELF; [zipAligned16k] is null when the entry is compressed. */
data class NativeLib(val path: String, val abi: String, val loadAlignment: Long, val zipAligned16k: Boolean?) {
	val is64Bit get() = abi == "arm64-v8a" || abi == "x86_64"
	val supports16k get() = loadAlignment >= 0x4000 && zipAligned16k != false
}

data class ArtifactInfo(
	val file: File,
	val type: ArtifactType,
	val sizeBytes: Long,
	val packageName: String,
	val versionName: String?,
	val versionCode: Long?,
	val minSdk: Int?,
	val targetSdk: Int?,
	val debuggable: Boolean,
	val testOnly: Boolean,
	val allowBackup: Boolean,
	val cleartextTraffic: Boolean?,
	val hasNetworkSecurityConfig: Boolean,
	val permissions: List<String>,
	val components: List<Component>,
	val nativeLibs: List<NativeLib>,
	val sizeByCategory: Map<String, Long>,
	val signature: SignatureReport,
) {
	val signingStatus: SigningStatus
		get() = when {
			!signature.signed -> SigningStatus.UNSIGNED
			!signature.valid -> SigningStatus.INVALID
			signature.certificates.any { it.isDebugCertificate } -> SigningStatus.DEBUG_SIGNED
			else -> SigningStatus.SIGNED
		}

	/** Android refuses unsigned APKs, and a bundle is never installable as such. */
	val installable: Boolean
		get() = type == ArtifactType.APK && signingStatus in setOf(SigningStatus.SIGNED, SigningStatus.DEBUG_SIGNED)
}

object ArtifactInspector {
	fun inspect(file: File): ArtifactInfo {
		val type = ArtifactType.detect(file)
		ZipFile(file).use { zip ->
			val manifestPath = if (type == ArtifactType.APK) "AndroidManifest.xml" else "base/manifest/AndroidManifest.xml"
			val entry = requireNotNull(zip.getEntry(manifestPath)) { "$manifestPath is missing" }
			require(entry.size in 1..(16L shl 20)) { "Unreasonable manifest size" }
			val raw = zip.getInputStream(entry).use { it.readBytes() }
			val m = if (type == ArtifactType.APK) BinaryXmlParser.parse(raw) else ProtoXmlParser.parse(raw)
			val app = m.child("application")
			val sdk = m.child("uses-sdk")
			val minSdk = sdk?.get("minSdkVersion")?.toIntOrNull()
			return ArtifactInfo(
				file = file,
				type = type,
				sizeBytes = file.length(),
				packageName = m["package"].orEmpty(),
				versionName = m["versionName"],
				versionCode = m["versionCode"]?.toLongOrNull()?.let { low ->
					((m["versionCodeMajor"]?.toLongOrNull() ?: 0) shl 32) or (low and 0xFFFFFFFFL)
				},
				minSdk = minSdk,
				// The platform treats a missing targetSdkVersion as equal to minSdkVersion.
				targetSdk = sdk?.get("targetSdkVersion")?.toIntOrNull() ?: minSdk,
				// A resource reference cannot be resolved here, so anything but a plain "false" counts as set.
				debuggable = app?.get("debuggable").let { it != null && it != "false" },
				testOnly = app?.get("testOnly").let { it != null && it != "false" },
				allowBackup = app?.get("allowBackup") != "false",
				cleartextTraffic = app?.get("usesCleartextTraffic")?.toBooleanStrictOrNull(),
				hasNetworkSecurityConfig = app?.get("networkSecurityConfig") != null,
				permissions = (m.all("uses-permission") + m.all("uses-permission-sdk-23")).mapNotNull { it["name"] }.distinct().sorted(),
				components = app?.children.orEmpty()
					.filter { it.name in setOf("activity", "activity-alias", "service", "receiver", "provider") }
					.map { c ->
						Component(
							c.name, c["name"].orEmpty(), c["exported"]?.toBooleanStrictOrNull(),
							c.child("intent-filter") != null, c["permission"], c["foregroundServiceType"],
						)
					},
				nativeLibs = nativeLibs(file, zip, type),
				sizeByCategory = sizes(zip),
				signature = ArtifactSigner.verify(file),
			)
		}
	}

	/** Finds build outputs below a project, newest first, skipping intermediates. */
	fun findOutputs(projectDir: File): List<File> = projectDir.walkTopDown()
		.onEnter { it.name !in setOf(".git", ".gradle", "intermediates", "node_modules", "src") }
		.filter { it.isFile && it.extension in setOf("apk", "aab") && "/outputs/" in it.invariantSeparatorsPath }
		.sortedByDescending { it.lastModified() }
		.toList()

	private fun sizes(zip: ZipFile): Map<String, Long> {
		val out = sortedMapOf<String, Long>()
		for (e in zip.entries()) {
			val n = e.name
			val key = when {
				n.endsWith(".dex") -> "dex"
				n.startsWith("lib/") || "/lib/" in n -> "native"
				n.startsWith("res/") || "/res/" in n || n.endsWith("resources.arsc") || n.endsWith("resources.pb") -> "resources"
				n.startsWith("assets/") || "/assets/" in n -> "assets"
				else -> "other"
			}
			out[key] = (out[key] ?: 0) + maxOf(e.compressedSize, 0)
		}
		return out
	}

	private fun nativeLibs(file: File, zip: ZipFile, type: ArtifactType): List<NativeLib> {
		val pattern = if (type == ArtifactType.APK) Regex("lib/([^/]+)/[^/]+\\.so") else Regex("[^/]+/lib/([^/]+)/[^/]+\\.so")
		val found = zip.entries().toList().mapNotNull { e -> pattern.matchEntire(e.name)?.let { e to it.groupValues[1] } }
		if (found.isEmpty()) return emptyList()
		val offsets = if (type == ArtifactType.APK) ZipOffsets.dataOffsets(file) else emptyMap()
		return found.map { (e, abi) ->
			val aligned = offsets[e.name]?.takeIf { e.method == ZipEntry.STORED }?.let { it % 0x4000 == 0L }
			NativeLib(e.name, abi, zip.getInputStream(e).use { elfAlignment(it.readNBytesCompat(64 * 1024)) }, aligned)
		}
	}

	private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
		val buf = ByteArray(n)
		var off = 0
		while (off < n) { val r = read(buf, off, n - off); if (r < 0) break; off += r }
		return buf.copyOf(off)
	}

	/** Smallest p_align over PT_LOAD segments, or 0 when the header cannot be read. */
	internal fun elfAlignment(h: ByteArray): Long {
		if (h.size < 64 || h[0] != 0x7F.toByte() || h[1] != 'E'.code.toByte()) return 0
		val is64 = h[4].toInt() == 2
		val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
		val phoff = if (is64) b.getLong(32) else b.getInt(28).toLong()
		val entSize = b.getShort(if (is64) 54 else 42).toInt()
		val num = b.getShort(if (is64) 56 else 44).toInt()
		var min = Long.MAX_VALUE
		for (i in 0 until num) {
			val p = (phoff + i.toLong() * entSize).toInt()
			if (p < 0 || p + entSize > h.size) return 0
			if (b.getInt(p) == 1) min = minOf(min, if (is64) b.getLong(p + 48) else b.getInt(p + 28).toLong())
		}
		return if (min == Long.MAX_VALUE) 0 else min
	}
}

/** Reads entry data offsets from the central directory; java.util.zip does not expose them. */
internal object ZipOffsets {
	fun dataOffsets(file: File): Map<String, Long> = RandomAccessFile(file, "r").use { f ->
		val tailLen = minOf(f.length(), 65557L).toInt()
		val tail = ByteArray(tailLen)
		f.seek(f.length() - tailLen)
		f.readFully(tail)
		val t = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
		val eocd = (tailLen - 22 downTo 0).firstOrNull { t.getInt(it) == 0x06054b50 } ?: return emptyMap()
		val cdSize = t.getInt(eocd + 12)
		val cdOffset = t.getInt(eocd + 16).toLong() and 0xFFFFFFFFL
		if (cdOffset == 0xFFFFFFFFL || cdOffset + cdSize > f.length()) return emptyMap()
		val cd = ByteArray(cdSize)
		f.seek(cdOffset)
		f.readFully(cd)
		val c = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN)
		val out = HashMap<String, Long>()
		val local = ByteArray(30)
		var p = 0
		while (p + 46 <= cdSize && c.getInt(p) == 0x02014b50) {
			val nameLen = c.getShort(p + 28).toInt() and 0xFFFF
			val extraLen = c.getShort(p + 30).toInt() and 0xFFFF
			val commentLen = c.getShort(p + 32).toInt() and 0xFFFF
			val header = c.getInt(p + 42).toLong() and 0xFFFFFFFFL
			f.seek(header)
			f.readFully(local)
			val l = ByteBuffer.wrap(local).order(ByteOrder.LITTLE_ENDIAN)
			out[String(cd, p + 46, nameLen, Charsets.UTF_8)] =
				header + 30 + (l.getShort(26).toInt() and 0xFFFF) + (l.getShort(28).toInt() and 0xFFFF)
			p += 46 + nameLen + extraLen + commentLen
		}
		out
	}
}
