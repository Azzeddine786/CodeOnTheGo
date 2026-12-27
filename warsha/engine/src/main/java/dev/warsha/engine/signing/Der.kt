package dev.warsha.engine.signing

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** The small DER subset needed to encode a self-signed X.509 certificate. */
internal object Der {
	fun tlv(tag: Int, body: ByteArray): ByteArray {
		val out = ByteArrayOutputStream()
		out.write(tag)
		if (body.size < 0x80) out.write(body.size) else {
			val len = BigInteger.valueOf(body.size.toLong()).toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
			out.write(0x80 or len.size)
			out.write(len)
		}
		out.write(body)
		return out.toByteArray()
	}

	fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
	fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))
	fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
	fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))
	fun printable(s: String) = tlv(0x13, s.toByteArray(Charsets.US_ASCII))
	fun bits(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
	val NULL = byteArrayOf(5, 0)

	fun oid(dotted: String): ByteArray {
		val p = dotted.split('.').map { it.toLong() }
		val out = ByteArrayOutputStream()
		out.write((p[0] * 40 + p[1]).toInt())
		for (n in p.drop(2)) {
			var shift = 63
			while (shift > 0 && (n shr shift) == 0L) shift -= 7
			while (shift >= 0) {
				val b = ((n shr shift) and 0x7F).toInt()
				out.write(if (shift > 0) b or 0x80 else b)
				shift -= 7
			}
		}
		return tlv(0x06, out.toByteArray())
	}

	/** RFC 5280: UTCTime through 2049, GeneralizedTime from 2050. */
	fun time(d: Date): ByteArray {
		fun fmt(p: String) = SimpleDateFormat(p, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(d)
		return if (fmt("yyyy").toInt() < 2050) tlv(0x17, fmt("yyMMddHHmmss'Z'").toByteArray())
		else tlv(0x18, fmt("yyyyMMddHHmmss'Z'").toByteArray())
	}

	private fun concat(parts: Array<out ByteArray>): ByteArray =
		ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
}
