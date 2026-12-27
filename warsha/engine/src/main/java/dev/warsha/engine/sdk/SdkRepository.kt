package dev.warsha.engine.sdk

import dev.warsha.engine.CancelToken
import dev.warsha.engine.project.ProjectImporter
import dev.warsha.engine.toHex
import org.w3c.dom.Element
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory

data class SdkPackage(val path: String, val name: String, val revision: String, val licenseId: String, val sizeBytes: Long, val sha1: String, val url: String) {
	/** platforms;android-36 lives in platforms/android-36. */
	val folder get() = path.replace(';', '/')
}

data class SdkCatalog(val packages: List<SdkPackage>, val licenses: Map<String, String>)

data class InstalledSdkPackage(val path: String, val revision: String, val sizeBytes: Long)

/**
 * Google's SDK repository, limited to packages that work on a phone. Platforms and sources contain no native
 * code; Google builds everything else (build-tools, platform-tools, emulator, NDK) for x86-64 desktops only, so
 * offering those would install programs that cannot start. The IDE brings its own ARM builds of them.
 */
class SdkRepository(private val sdkDir: File, baseUrl: String = "https://dl.google.com/android/repository/") {
	private val base = URL(baseUrl)

	init { require(base.protocol == "https" || base.host == "127.0.0.1") { "The SDK repository address must use https" } }

	fun fetch(cancel: CancelToken): SdkCatalog = open(URL(base, "repository2-3.xml"), cancel) { stream, _ -> parse(stream) }

	fun installed(): List<InstalledSdkPackage> = listOf("platforms", "sources", "build-tools", "platform-tools", "cmdline-tools", "ndk").flatMap { kind ->
		val dir = File(sdkDir, kind)
		val dirs = if (File(dir, "source.properties").isFile) listOf(dir) else dir.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }
		dirs.map { d ->
			val p = Properties().apply { File(d, "source.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) } }
			InstalledSdkPackage(d.relativeTo(sdkDir).invariantSeparatorsPath.replace('/', ';'), p.getProperty("Pkg.Revision", "?"), d.walkTopDown().filter { it.isFile }.sumOf { it.length() })
		}
	}

	/** Downloads, verifies and unpacks. Either the finished package appears or nothing does. */
	fun install(p: SdkPackage, licenseAccepted: Boolean, cancel: CancelToken, onProgress: (bytes: Long, total: Long) -> Unit = { _, _ -> }): File {
		require(licenseAccepted) { "The license '${p.licenseId}' was not accepted" }
		val target = File(sdkDir, p.folder)
		require(!target.exists()) { "${p.path} is already installed" }
		// Unpacking needs room next to the archive; platforms expand to roughly four times their download size.
		val need = p.sizeBytes * 5
		if (sdkDir.usableSpace < need) throw IOException("Not enough free space: ${need shr 20} MB needed, ${sdkDir.usableSpace shr 20} MB free")
		target.parentFile.mkdirs()
		val archive = File(target.parentFile, ".${target.name}.download")
		try {
			open(URL(base, p.url), cancel) { stream, _ ->
				val md = MessageDigest.getInstance("SHA-1")
				archive.outputStream().use { o ->
					val buf = ByteArray(1 shl 16)
					var done = 0L
					while (true) {
						cancel.check()
						val n = stream.read(buf)
						if (n < 0) break
						done += n
						if (done > p.sizeBytes) throw IOException("The download is larger than announced")
						md.update(buf, 0, n)
						o.write(buf, 0, n)
						onProgress(done, p.sizeBytes)
					}
				}
				if (!md.digest().toHex().equals(p.sha1, true)) throw IOException("The download is damaged: its checksum does not match")
			}
			return archive.inputStream().use { ProjectImporter.unzip(it, target) }
		} finally {
			archive.delete()
		}
	}

	private fun <T> open(url: URL, cancel: CancelToken, read: (InputStream, Long) -> T): T {
		cancel.check()
		require(url.protocol == base.protocol && url.host == base.host) { "Unexpected download address: $url" }
		val c = url.openConnection() as HttpURLConnection
		c.connectTimeout = 20_000
		c.readTimeout = 60_000
		c.instanceFollowRedirects = false
		try {
			if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode} from ${url.host}")
			return c.inputStream.use { read(it, c.contentLengthLong) }
		} finally {
			c.disconnect()
		}
	}

	internal fun parse(stream: InputStream): SdkCatalog {
		val factory = DocumentBuilderFactory.newInstance().apply { runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } }
		val root = factory.newDocumentBuilder().parse(stream).documentElement
		val licenses = children(root, "license").associate { it.getAttribute("id") to it.textContent.trim() }
		val stable = children(root, "channel").filter { it.textContent.trim() == "stable" }.map { it.getAttribute("id") }.toSet()
		val packages = children(root, "remotePackage").mapNotNull { p ->
			val path = p.getAttribute("path")
			if (!PORTABLE.matches(path) || p.getAttribute("obsolete") == "true") return@mapNotNull null
			if (stable.isNotEmpty() && child(p, "channelRef")?.getAttribute("ref") !in stable) return@mapNotNull null
			val file = child(p, "archives")?.let { child(it, "archive") }?.let { child(it, "complete") } ?: return@mapNotNull null
			val rev = child(p, "revision")
			SdkPackage(
				path, text(p, "display-name") ?: path, listOfNotNull(rev?.let { text(it, "major") }, rev?.let { text(it, "minor") }).joinToString(".").ifEmpty { "?" },
				child(p, "uses-license")?.getAttribute("ref").orEmpty(), text(file, "size")?.toLongOrNull() ?: return@mapNotNull null,
				text(file, "checksum") ?: return@mapNotNull null, text(file, "url") ?: return@mapNotNull null,
			)
		}
		return SdkCatalog(packages.sortedWith(compareBy({ it.path.substringBefore(';') }, { -(it.path.substringAfterLast('-').toDoubleOrNull() ?: 0.0) })), licenses)
	}

	private fun children(e: Element, name: String): List<Element> = (0 until e.childNodes.length).map { e.childNodes.item(it) }.filterIsInstance<Element>().filter { it.tagName.substringAfter(':') == name }
	private fun child(e: Element, name: String) = children(e, name).firstOrNull()
	private fun text(e: Element, name: String) = child(e, name)?.textContent?.trim()?.ifEmpty { null }

	private companion object {
		val PORTABLE = Regex("(platforms|sources);android-\\d+(\\.\\d+)?")
	}
}
