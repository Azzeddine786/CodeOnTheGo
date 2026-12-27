package dev.warsha.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowCompat
import dev.warsha.engine.agents.RunStatus
import dev.warsha.engine.agents.TaskStatus
import dev.warsha.engine.signing.WrongPasswordException
import java.io.File

fun Context.dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()

/** Colors come from the IDE's theme, so the screens follow its light, dark and custom themes. */
enum class Tone(val attr: Int = 0, val res: Int = 0) {
	TEXT(R.attr.colorOnSurface), MUTED(R.attr.colorOnSurfaceVariant), PAGE(R.attr.colorSurface), CARD(R.attr.colorSurfaceContainerLow),
	LINE(R.attr.colorOutlineVariant), ACCENT(R.attr.colorPrimary), ON_ACCENT(R.attr.colorOnPrimary), BAD(R.attr.colorError),
	OK(res = R.color.warsha_ok), WARN(res = R.color.warsha_warn), ADDED(res = R.color.warsha_diff_add), REMOVED(res = R.color.warsha_diff_del),
}

fun Context.color(t: Tone): Int {
	if (t.res != 0) return getColor(t.res)
	val v = TypedValue()
	check(theme.resolveAttribute(t.attr, v, true)) { "The theme does not define $t" }
	return if (v.resourceId != 0) getColor(v.resourceId) else v.data
}

fun Context.label(s: RunStatus): String = getString(
	when (s) {
		RunStatus.READY -> R.string.warsha_st_READY
		RunStatus.RUNNING -> R.string.warsha_st_RUNNING
		RunStatus.WAITING_APPROVAL -> R.string.warsha_st_WAITING_APPROVAL
		RunStatus.WAITING_NETWORK -> R.string.warsha_st_WAITING_NETWORK
		RunStatus.WAITING_BUILD -> R.string.warsha_st_WAITING_BUILD
		RunStatus.PAUSED -> R.string.warsha_st_PAUSED
		RunStatus.BUDGET_EXCEEDED -> R.string.warsha_st_BUDGET_EXCEEDED
		RunStatus.COMPLETED -> R.string.warsha_st_COMPLETED
		RunStatus.FAILED -> R.string.warsha_st_FAILED
		RunStatus.CANCELLED -> R.string.warsha_st_CANCELLED
	},
)

fun Context.label(s: TaskStatus): String = getString(
	when (s) {
		TaskStatus.PENDING -> R.string.warsha_st_PENDING
		TaskStatus.RUNNING -> R.string.warsha_st_RUNNING
		TaskStatus.WAITING_APPROVAL -> R.string.warsha_st_WAITING_APPROVAL
		TaskStatus.WAITING_BUILD -> R.string.warsha_st_WAITING_BUILD
		TaskStatus.DONE -> R.string.warsha_st_DONE
		TaskStatus.FAILED -> R.string.warsha_st_FAILED
		TaskStatus.SKIPPED -> R.string.warsha_st_SKIPPED
		TaskStatus.CANCELLED -> R.string.warsha_st_CANCELLED
	},
)

fun EditText.chars() = CharArray(text.length).also { text.getChars(0, text.length, it, 0) }

/** Views are built in code: the screens are lists of text and buttons, and there is no layout to keep in step. */
abstract class BaseActivity : AppCompatActivity() {
	protected lateinit var body: LinearLayout
	private var nextRequest = 0
	private val results = HashMap<Int, (Uri) -> Unit>()

	/** Lets a screen redraw itself without jumping back to the top. */
	protected var scrollPosition: Int
		get() = if (::body.isInitialized) (body.parent as View).scrollY else 0
		set(y) { (body.parent as View).let { v -> v.post { v.scrollTo(0, y) } } }

	/** Redrawing between finger down and up would swallow the tap. */
	protected var touching = false
		private set

	override fun dispatchTouchEvent(e: MotionEvent): Boolean {
		touching = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
		return super.dispatchTouchEvent(e)
	}

	override fun onCreate(b: Bundle?) {
		Warsha.host.applyTheme(this)
		super.onCreate(b)
		window.statusBarColor = color(Tone.PAGE)
		window.navigationBarColor = color(Tone.PAGE)
		val light = ColorUtils.calculateLuminance(color(Tone.PAGE)) > 0.5
		WindowCompat.getInsetsController(window, window.decorView).run {
			isAppearanceLightStatusBars = light
			isAppearanceLightNavigationBars = light
		}
		supportActionBar?.hide()
	}

	protected fun screen(title: String, back: Boolean = true) {
		val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(color(Tone.PAGE)) }
		val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(if (back) 4 else 20), dp(8), dp(20), dp(8)) }
		if (back) head.addView(TextView(this).apply {
			text = if (resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL) "\u2192" else "\u2190"
			textSize = 24f
			gravity = Gravity.CENTER
			minWidth = dp(48)
			minHeight = dp(48)
			contentDescription = getString(R.string.warsha_close)
			setTextColor(color(Tone.TEXT))
			setOnClickListener { finish() }
		})
		head.addView(TextView(this).apply { text = title; textSize = 22f; typeface = Typeface.DEFAULT_BOLD; setTextColor(color(Tone.TEXT)); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL })
		column.addView(head)
		body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), dp(32)) }
		column.addView(ScrollView(this).apply { isFillViewport = true; addView(body) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
		setContentView(column)
	}

	protected fun <T : View> LinearLayout.put(v: T, top: Int = 0): T = v.also { addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }) }

	protected fun LinearLayout.text(s: CharSequence, size: Float = 16f, tint: Tone = Tone.TEXT, bold: Boolean = false, top: Int = 0): TextView =
		put(TextView(context).apply { text = s; textSize = size; setTextColor(color(tint)); if (bold) typeface = Typeface.DEFAULT_BOLD; setLineSpacing(0f, 1.15f) }, top)

	protected fun LinearLayout.heading(s: String) = text(s, 18f, bold = true, top = 24)
	protected fun LinearLayout.note(s: String, top: Int = 4) = text(s, 14f, Tone.MUTED, top = top)

	protected fun LinearLayout.button(s: String, primary: Boolean = false, top: Int = 10, tap: () -> Unit): Button = put(Button(context, null, 0).apply {
		text = s
		isAllCaps = false
		textSize = 16f
		gravity = Gravity.CENTER
		minHeight = dp(52)
		setPadding(dp(16), dp(8), dp(16), dp(8))
		setTextColor(color(if (primary) Tone.ON_ACCENT else Tone.ACCENT))
		background = ripple(box(if (primary) Tone.ACCENT else Tone.CARD, if (primary) Tone.ACCENT else Tone.LINE))
		isFocusable = true
		isClickable = true
		setOnClickListener { tap() }
	}, top)

	protected fun LinearLayout.card(top: Int = 10, tap: (() -> Unit)? = null, fill: LinearLayout.() -> Unit): LinearLayout = put(LinearLayout(context).apply {
		orientation = LinearLayout.VERTICAL
		setPadding(dp(16), dp(14), dp(16), dp(14))
		background = box(Tone.CARD, Tone.LINE).let { if (tap == null) it else ripple(it) }
		if (tap != null) { isFocusable = true; setOnClickListener { tap() } }
		fill()
	}, top)

	protected fun LinearLayout.field(label: String, value: String = "", type: Int = InputType.TYPE_CLASS_TEXT, lines: Int = 1, hint: String = ""): EditText {
		val caption = text(label, 14f, Tone.MUTED, top = 14)
		return put(EditText(context).apply {
			id = View.generateViewId()
			caption.labelFor = id
			inputType = type
			this.hint = hint
			setText(value)
			textSize = 16f
			setTextColor(color(Tone.TEXT))
			setHintTextColor(color(Tone.MUTED))
			background = box(Tone.CARD, Tone.LINE)
			setPadding(dp(14), dp(12), dp(14), dp(12))
			minHeight = dp(52)
			if (lines > 1) { minLines = lines; gravity = Gravity.TOP or Gravity.START }
		}, 6)
	}

	protected fun LinearLayout.check(s: String, on: Boolean = false, change: (Boolean) -> Unit = {}): CheckBox = put(CheckBox(context).apply {
		text = s
		textSize = 16f
		setTextColor(color(Tone.TEXT))
		minHeight = dp(48)
		isChecked = on
		setOnCheckedChangeListener { _, v -> change(v) }
	}, 6)

	private fun box(fill: Tone, line: Tone) = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(color(fill)); setStroke(dp(1), color(line)) }
	private fun ripple(d: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(color(Tone.LINE)), d, null)

	/** Runs [work] off the main thread and hands the result back only while the screen still exists. */
	protected fun <T> background(work: () -> T, failed: (Throwable) -> Unit = ::explain, done: (T) -> Unit) = Warsha.io.execute {
		val r = runCatching(work)
		runOnUiThread { if (!isDestroyed) r.fold(done, failed) }
	}

	protected fun explain(e: Throwable) {
		val text = if (e is WrongPasswordException || e is java.security.UnrecoverableKeyException) getString(R.string.warsha_wrong_password) else e.message ?: e.javaClass.simpleName
		AlertDialog.Builder(this).setTitle(R.string.warsha_error_title).setMessage(text).setPositiveButton(R.string.warsha_ok, null).show()
	}

	protected fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

	protected fun form(title: String, action: String, build: LinearLayout.() -> Unit, submit: () -> String?) {
		val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(4), dp(24), dp(8)); build() }
		val d = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(box) }).setPositiveButton(action, null).setNegativeButton(R.string.warsha_cancel, null).create()
		// The default click handler closes the dialog even when the input is invalid, so it is replaced.
		d.setOnShowListener { d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit()?.let(::toast) ?: d.dismiss() } }
		d.show()
	}

	protected fun copy(s: String) {
		getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Warsha", s))
		toast(getString(R.string.warsha_copied))
	}

	protected fun shareText(s: String) = startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s), getString(R.string.warsha_share)))

	// ---- system file picker ----

	protected fun pick(done: (Uri) -> Unit) = request(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), done)
	protected fun saveAs(name: String, done: (Uri) -> Unit) = request(Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, name), done)

	private fun request(i: Intent, done: (Uri) -> Unit) {
		val code = 100 + nextRequest++ % 1000
		results[code] = done
		try { @Suppress("DEPRECATION") startActivityForResult(i.addCategory(Intent.CATEGORY_OPENABLE), code) } catch (e: ActivityNotFoundException) { explain(e) }
	}

	@Deprecated("Deprecated in Java")
	override fun onActivityResult(code: Int, result: Int, data: Intent?) {
		@Suppress("DEPRECATION") super.onActivityResult(code, result, data)
		val done = results.remove(code) ?: return
		if (result == RESULT_OK) data?.data?.let(done)
	}

	protected fun displayName(u: Uri): String {
		val name = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
		return (name ?: "file").replace(Regex("[/\\\\\u0000]"), "_")
	}

	/** Worker thread only. The copy keeps the original name because reports show it. */
	protected fun copyIn(u: Uri): File {
		val dir = File(cacheDir, "in").apply { deleteRecursively(); mkdirs() }
		return File(dir, displayName(u)).also { f -> contentResolver.openInputStream(u)!!.use { i -> f.outputStream().use { i.copyTo(it) } } }
	}

	protected fun copyOut(f: File, u: Uri) { contentResolver.openOutputStream(u, "wt")!!.use { o -> f.inputStream().use { it.copyTo(o) } } }

	protected fun secure() = window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)

	companion object {
		const val PASSWORD = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
		const val PLAIN = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
	}
}
