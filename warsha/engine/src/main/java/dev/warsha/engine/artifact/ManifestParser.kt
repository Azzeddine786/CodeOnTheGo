package dev.warsha.engine.artifact

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One manifest element. Attribute keys are plain names ("exported"); android: and unqualified names do not collide in practice. */
class XmlElement(val name: String, val attributes: Map<String, String>) {
	val children = ArrayList<XmlElement>()
	operator fun get(attr: String): String? = attributes[attr]
	fun child(n: String) = children.firstOrNull { it.name == n }
	fun all(n: String) = children.filter { it.name == n }
}

/** Compiled binary XML, as stored in an APK. */
internal object BinaryXmlParser {
	/** Attribute names may be stripped or obfuscated, so framework resource IDs take precedence. */
	private val FRAMEWORK_ATTRS = mapOf(
		0x01010001 to "label", 0x01010003 to "name", 0x01010006 to "permission", 0x0101000f to "debuggable",
		0x01010010 to "exported", 0x0101020c to "minSdkVersion", 0x0101021b to "versionCode", 0x0101021c to "versionName",
		0x01010270 to "targetSdkVersion", 0x01010271 to "maxSdkVersion", 0x01010272 to "testOnly", 0x01010280 to "allowBackup",
		0x010104ea to "extractNativeLibs", 0x010104ec to "usesCleartextTraffic", 0x01010527 to "networkSecurityConfig",
		0x01010576 to "versionCodeMajor", 0x01010599 to "foregroundServiceType",
	)

	fun parse(bytes: ByteArray): XmlElement {
		val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
		require(b.remaining() > 8 && b.getShort(0).toInt() == 0x0003) { "Not a binary XML file" }
		var strings: List<String> = emptyList()
		var ids = IntArray(0)
		val stack = ArrayDeque<XmlElement>()
		var root: XmlElement? = null
		var pos = b.getShort(2).toInt()
		while (pos + 8 <= bytes.size) {
			val type = b.getShort(pos).toInt() and 0xFFFF
			val header = b.getShort(pos + 2).toInt() and 0xFFFF
			val size = b.getInt(pos + 4)
			if (size < 8 || pos + size > bytes.size) break
			when (type) {
				0x0001 -> strings = stringPool(b, pos)
				0x0180 -> ids = IntArray((size - header) / 4) { b.getInt(pos + header + it * 4) }
				0x0102 -> {
					val ext = pos + header
					val attrStart = b.getShort(ext + 8).toInt() and 0xFFFF
					val attrSize = b.getShort(ext + 10).toInt() and 0xFFFF
					val count = b.getShort(ext + 12).toInt() and 0xFFFF
					val attrs = LinkedHashMap<String, String>()
					for (i in 0 until count) {
						val a = ext + attrStart + i * attrSize
						val nameIdx = b.getInt(a + 4)
						val name = ids.getOrNull(nameIdx)?.let { FRAMEWORK_ATTRS[it] } ?: strings.getOrNull(nameIdx) ?: continue
						val raw = b.getInt(a + 8)
						val data = b.getInt(a + 16)
						attrs[name] = when (bytes[a + 15].toInt() and 0xFF) {
							0x03 -> strings.getOrNull(data) ?: ""
							0x01, 0x02 -> "@0x%08x".format(data)
							0x12 -> (data != 0).toString()
							0x11 -> "0x%x".format(data)
							0x10 -> data.toString()
							else -> strings.getOrNull(raw) ?: data.toString()
						}
					}
					val el = XmlElement(strings.getOrElse(b.getInt(ext + 4)) { "" }, attrs)
					if (stack.isEmpty()) root = root ?: el else stack.last().children.add(el)
					stack.addLast(el)
				}
				0x0103 -> if (stack.isNotEmpty()) stack.removeLast()
			}
			pos += size
		}
		return requireNotNull(root) { "Manifest has no elements" }
	}

	private fun stringPool(b: ByteBuffer, base: Int): List<String> {
		val header = b.getShort(base + 2).toInt() and 0xFFFF
		val count = b.getInt(base + 8)
		val utf8 = b.getInt(base + 16) and 0x100 != 0
		val start = base + b.getInt(base + 20)
		return List(count) { i ->
			var p = start + b.getInt(base + header + i * 4)
			if (utf8) {
				fun len(): Int {
					val x = b.get(p++).toInt() and 0xFF
					return if (x and 0x80 != 0) ((x and 0x7F) shl 8) or (b.get(p++).toInt() and 0xFF) else x
				}
				len()
				val n = len()
				String(b.array(), p, n, Charsets.UTF_8)
			} else {
				var n = b.getShort(p).toInt() and 0xFFFF
				p += 2
				if (n and 0x8000 != 0) { n = ((n and 0x7FFF) shl 16) or (b.getShort(p).toInt() and 0xFFFF); p += 2 }
				String(b.array(), p, n * 2, Charsets.UTF_16LE)
			}
		}
	}
}

/** aapt.pb.XmlNode, as stored in an app bundle under base/manifest/. */
internal object ProtoXmlParser {
	fun parse(bytes: ByteArray): XmlElement =
		requireNotNull(node(Reader(bytes, 0, bytes.size))) { "Manifest has no elements" }

	private fun node(r: Reader): XmlElement? {
		var el: XmlElement? = null
		while (r.next()) if (r.field == 1 && r.wire == 2) el = element(r.sub()) else r.skip()
		return el
	}

	private fun element(r: Reader): XmlElement {
		var name = ""
		val attrs = LinkedHashMap<String, String>()
		val kids = ArrayList<XmlElement>()
		while (r.next()) when (r.field) {
			3 -> name = r.string()
			4 -> { val (k, v) = attribute(r.sub()); attrs[k] = v }
			5 -> node(r.sub())?.let { kids.add(it) }
			else -> r.skip()
		}
		return XmlElement(name, attrs).also { it.children.addAll(kids) }
	}

	private fun attribute(r: Reader): Pair<String, String> {
		var k = ""
		var v = ""
		while (r.next()) when (r.field) {
			2 -> k = r.string()
			3 -> v = r.string()
			else -> r.skip()
		}
		return k to v
	}

	private class Reader(val b: ByteArray, var p: Int, val end: Int) {
		var field = 0
		var wire = 0

		fun next(): Boolean {
			if (p >= end) return false
			val t = varint().toInt()
			field = t ushr 3
			wire = t and 7
			return true
		}

		fun varint(): Long {
			var r = 0L
			var s = 0
			while (true) {
				val x = b[p++].toInt()
				r = r or ((x and 0x7F).toLong() shl s)
				if (x and 0x80 == 0) return r
				s += 7
				require(s < 64) { "Malformed protobuf" }
			}
		}

		fun sub(): Reader {
			require(wire == 2) { "Malformed protobuf" }
			val n = varint().toInt()
			require(n >= 0 && p + n <= end) { "Malformed protobuf" }
			return Reader(b, p, p + n).also { p += n }
		}

		fun string(): String = sub().let { String(b, it.p, it.end - it.p, Charsets.UTF_8) }

		fun skip() {
			when (wire) {
				0 -> varint()
				1 -> p += 8
				2 -> sub()
				5 -> p += 4
				else -> throw IllegalArgumentException("Malformed protobuf")
			}
		}
	}
}
