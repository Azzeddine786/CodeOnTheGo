package dev.warsha.engine.agents

data class SecretFinding(val type: String, val line: Int, val preview: String)

/** Finds credentials in text. Used before anything is sent to a model, before commits and in the security audit. */
object SecretScanner {
	const val MARK = "\u2039redacted:"

	private val RULES = listOf(
		"private-key" to Regex("-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----[\\s\\S]*?(?:-----END (?:[A-Z]+ )?PRIVATE KEY-----|\\z)"),
		"google-api-key" to Regex("AIza[0-9A-Za-z_-]{35}"),
		"aws-key" to Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
		"github-token" to Regex("\\b(?:gh[pousr]_[A-Za-z0-9]{36,}|github_pat_[A-Za-z0-9_]{50,})"),
		"ai-key" to Regex("\\bsk-[A-Za-z0-9_-]{20,}"),
		"stripe-key" to Regex("\\b[sr]k_live_[0-9A-Za-z]{16,}"),
		"slack-token" to Regex("\\bxox[abprs]-[0-9A-Za-z-]{10,}"),
	)

	/** Group 2 is the value; assignments that read it from the environment or a property are not matched. */
	private val ASSIGNMENT = Regex(
		"(?i)((?:store|key)?_?-?(?:password|passwd|api_?-?key|secret(?:_?-?key)?|(?:[a-z]+_?-?)?token)[\"']?\\s*(?:=|:|\\s)\\s*[\"'])([^\"'\\s\$]{6,})([\"'])",
	)

	/** Names such as "user_password" are constants, not credentials. [redact] still hides them, to stay on the safe side. */
	private val PLAIN_WORDS = Regex("[A-Za-z]+([_.-][A-Za-z]+)*")
	private val GRADLE_PASSWORD = Regex("(?:store|key)Password")

	fun scan(text: String): List<SecretFinding> = buildList {
		fun line(offset: Int) = text.substring(0, offset).count { it == '\n' } + 1
		for ((type, re) in RULES) re.findAll(text).forEach { add(SecretFinding(type, line(it.range.first), it.value.take(6) + "\u2026")) }
		ASSIGNMENT.findAll(text).filterNot { m -> (PLAIN_WORDS.matches(m.groupValues[2]) && !GRADLE_PASSWORD.containsMatchIn(m.groupValues[1])) || RULES.any { it.second.containsMatchIn(m.groupValues[2]) } }
			.forEach { add(SecretFinding("hardcoded-credential", line(it.range.first), it.groupValues[1].trim('"', '\'', ' ').take(20))) }
	}

	fun redact(text: String): String {
		var t = text
		for ((type, re) in RULES) t = re.replace(t) { "$MARK$type\u203a" }
		return ASSIGNMENT.replace(t) { m ->
			if (m.groupValues[2].startsWith(MARK)) m.value else "${m.groupValues[1]}${MARK}credential\u203a${m.groupValues[3]}"
		}
	}
}
