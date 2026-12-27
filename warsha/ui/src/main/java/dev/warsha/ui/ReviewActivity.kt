package dev.warsha.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.LineBackgroundSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import dev.warsha.engine.agents.IdeHooks
import dev.warsha.engine.agents.FileChange
import dev.warsha.engine.agents.Supervisor
import dev.warsha.engine.agents.TaskState
import dev.warsha.engine.agents.UnifiedDiff

/** Shows every proposed line before anything reaches the project. */
class ReviewActivity : BaseActivity() {
	private val runId by lazy { intent.getStringExtra(AgentService.EXTRA_RUN)!! }
	private val taskId by lazy { intent.getStringExtra(EXTRA_TASK)!! }

	override fun onCreate(b: Bundle?) {
		super.onCreate(b)
		screen(getString(R.string.warsha_review_title))
		body.note(getString(R.string.warsha_checking))
		background({
			val t = AgentService.state(runId)?.task(taskId)
			t to t?.pendingChanges()?.map { it to it.diff() }.orEmpty()
		}) { (t, diffs) -> if (t == null || diffs.isEmpty()) finish() else show(t, diffs) }
	}

	private fun show(t: TaskState, diffs: List<Pair<FileChange, String>>) {
		screen(getString(R.string.warsha_review_title))
		body.text(t.title, bold = true)
		val boxes = LinkedHashMap<String, CheckBox>()
		for ((c, diff) in diffs) {
			val (add, del) = UnifiedDiff.stats(c.before, c.after)
			boxes[c.path] = body.check("${c.path}\n${c.kind}  +$add \u2212$del", on = !c.sensitive).apply { textDirection = View.TEXT_DIRECTION_LTR }
			if (c.sensitive) body.text(getString(R.string.warsha_sensitive), 14f, Tone.WARN)
			val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
			// Long diffs are split over several views: one huge TextView would freeze the screen.
			diff.trimEnd('\n').lines().drop(2).chunked(400).forEach { column.addView(code(it), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
			body.put(HorizontalScrollView(this).apply { isFillViewport = true; setBackgroundColor(color(Tone.CARD)); addView(column) }, 4)
		}
		val comment = body.field(getString(R.string.warsha_comment_hint))
		body.button(getString(R.string.warsha_approve_selected), primary = true, top = 16) { decide(boxes.filterValues { it.isChecked }.keys.toSet(), comment.text.toString()) }
		body.button(getString(R.string.warsha_reject_all)) { decide(emptySet(), comment.text.toString()) }
	}

	private fun code(lines: List<String>): TextView {
		val s = SpannableStringBuilder()
		for (l in lines) {
			val start = s.length
			s.append(l).append('\n')
			val fill = when (l.firstOrNull()) { '+' -> Tone.ADDED; '-' -> Tone.REMOVED; '@' -> Tone.LINE; else -> null } ?: continue
			s.setSpan(FullLine(color(fill)), start, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
		}
		return TextView(this).apply {
			text = s
			typeface = Typeface.MONOSPACE
			textSize = 13f
			gravity = Gravity.LEFT
			textDirection = View.TEXT_DIRECTION_LTR
			setTextColor(color(Tone.TEXT))
			setHorizontallyScrolling(true)
			setTextIsSelectable(true)
			setPadding(dp(8), 0, dp(8), 0)
		}
	}

	private fun decide(paths: Set<String>, comment: String) = background({
		val live = AgentService.current?.takeIf { it.run.id == runId }
		(live ?: Supervisor(Warsha.store, Warsha.store.load(runId)!!, emptyMap(), IdeHooks.of(null))).review(taskId, paths, comment.trim())
	}) { AgentService.run(this, runId); finish() }

	private class FullLine(private val fill: Int) : LineBackgroundSpan {
		override fun drawBackground(c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, line: Int) {
			val old = p.color
			p.color = fill
			c.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), p)
			p.color = old
		}
	}

	companion object { const val EXTRA_TASK = "task" }
}
