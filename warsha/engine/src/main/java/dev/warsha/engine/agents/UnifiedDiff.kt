package dev.warsha.engine.agents

/** Myers diff rendered in unified format that `patch` and `git apply` accept. */
object UnifiedDiff {
	private const val CONTEXT = 3
	private const val MAX_EDITS = 3000

	enum class Kind { SAME, ADD, DEL }
	data class Line(val kind: Kind, val text: String, val noNewline: Boolean = false)

	fun stats(before: String?, after: String?): Pair<Int, Int> =
		lines(before, after).let { l -> l.count { it.kind == Kind.ADD } to l.count { it.kind == Kind.DEL } }

	fun render(path: String, before: String?, after: String?): String {
		val all = lines(before, after)
		if (all.all { it.kind == Kind.SAME }) return ""
		val sb = StringBuilder()
		sb.append("--- ").append(if (before == null) "/dev/null" else "a/$path").append('\n')
		sb.append("+++ ").append(if (after == null) "/dev/null" else "b/$path").append('\n')
		var i = 0
		var a = 0
		var b = 0
		while (i < all.size) {
			if (all[i].kind == Kind.SAME) { i++; a++; b++; continue }
			val start = maxOf(0, i - CONTEXT)
			var end = i
			var same = 0
			while (end < all.size && same <= 2 * CONTEXT) { if (all[end].kind == Kind.SAME) same++ else same = 0; end++ }
			end -= maxOf(0, same - CONTEXT)
			val hunk = all.subList(start, end)
			val lead = i - start
			val aLen = hunk.count { it.kind != Kind.ADD }
			val bLen = hunk.count { it.kind != Kind.DEL }
			sb.append("@@ -").append(range(a - lead, aLen)).append(" +").append(range(b - lead, bLen)).append(" @@\n")
			for (l in hunk) {
				sb.append(when (l.kind) { Kind.SAME -> ' '; Kind.ADD -> '+'; Kind.DEL -> '-' }).append(l.text).append('\n')
				if (l.noNewline) sb.append("\\ No newline at end of file\n")
			}
			a += aLen - lead
			b += bLen - lead
			i = end
		}
		return sb.toString()
	}

	private fun range(zeroBased: Int, len: Int) = "${if (len == 0) zeroBased else zeroBased + 1},$len"

	fun lines(before: String?, after: String?): List<Line> {
		// A missing final newline is part of the line's identity, otherwise that change would be invisible.
		val x = split(before.orEmpty())
		val y = split(after.orEmpty())
		var p = 0
		while (p < x.size && p < y.size && x[p] == y[p]) p++
		var s = 0
		while (s < x.size - p && s < y.size - p && x[x.size - 1 - s] == y[y.size - 1 - s]) s++
		fun line(k: Kind, t: String) = Line(k, t.removeSuffix("\n"), !t.endsWith("\n"))
		return buildList {
			for (i in 0 until p) add(line(Kind.SAME, x[i]))
			for ((k, t) in myers(x.subList(p, x.size - s), y.subList(p, y.size - s))) add(line(k, t))
			for (i in x.size - s until x.size) add(line(Kind.SAME, x[i]))
		}
	}

	private fun split(t: String): List<String> = buildList {
		var i = 0
		while (i < t.length) {
			val n = t.indexOf('\n', i).let { if (it < 0) t.length else it + 1 }
			add(t.substring(i, n))
			i = n
		}
	}

	private fun myers(a: List<String>, b: List<String>): List<Pair<Kind, String>> {
		val replaceAll = { a.map { Kind.DEL to it } + b.map { Kind.ADD to it } }
		if (a.isEmpty() || b.isEmpty()) return replaceAll()
		val max = a.size + b.size
		val limit = minOf(max, MAX_EDITS)
		val v = IntArray(2 * limit + 3)
		val off = limit + 1
		val trace = ArrayList<IntArray>()
		var found = -1
		outer@ for (d in 0..limit) {
			// Only diagonals within d have been written, so older rows can be stored compactly.
			trace.add(v.copyOfRange(off - d - 1, off + d + 2))
			for (k in -d..d step 2) {
				var x = if (k == -d || (k != d && v[off + k - 1] < v[off + k + 1])) v[off + k + 1] else v[off + k - 1] + 1
				var y = x - k
				while (x < a.size && y < b.size && a[x] == b[y]) { x++; y++ }
				v[off + k] = x
				if (x >= a.size && y >= b.size) { found = d; break@outer }
			}
		}
		if (found < 0) return replaceAll()
		val out = ArrayList<Pair<Kind, String>>()
		var x = a.size
		var y = b.size
		for (d in found downTo 0) {
			val row = trace[d]
			val o = d + 1
			val k = x - y
			val pk = if (k == -d || (k != d && row[o + k - 1] < row[o + k + 1])) k + 1 else k - 1
			val px = if (d == 0) 0 else row[o + pk]
			val py = if (d == 0) 0 else px - pk
			while (x > px && y > py) { out.add(Kind.SAME to a[x - 1]); x--; y-- }
			if (d > 0) if (x == px) { out.add(Kind.ADD to b[y - 1]); y-- } else { out.add(Kind.DEL to a[x - 1]); x-- }
		}
		return out.asReversed()
	}
}
