package dev.warsha.engine.agents

/** Final report built only from recorded facts. */
object RunReport {
	fun markdown(run: RunState): String = buildString {
		appendLine("# ${run.config.goal.lines().first().take(120)}")
		appendLine()
		appendLine("- Status: **${run.status}**")
		appendLine("- Verification: **${run.verify}**" + when {
			run.verify == VerifyStatus.PASSED -> " (${run.config.verifyTasks.joinToString(" ")})"
			run.config.verifyTasks.isEmpty() || run.verify == VerifyStatus.UNAVAILABLE -> " - the project was NOT built or tested in this run"
			else -> ""
		})
		run.progress?.let { (d, n) -> appendLine("- Tasks: $d of $n done") }
		appendLine("- Tokens: ${run.usage.input} in (${run.usage.cached} cached), ${run.usage.output} out")
		run.cost?.let { appendLine("- Estimated cost: ${"%.4f".format(java.util.Locale.US, it)}") }
		if (run.note.isNotBlank()) appendLine("- Note: ${run.note}")
		appendLine()
		appendLine("## Tasks")
		for (t in run.tasks) {
			appendLine("- **${t.title}** (${t.role.title}): ${t.status}${t.error?.let { " - $it" } ?: ""}")
			if (t.role != AgentRole.MANAGER) t.summary.lines().filter { it.isNotBlank() }.forEach { appendLine("  $it") }
			t.applied.groupBy { it.path }.keys.forEach { appendLine("  - `$it`") }
		}
		if (run.repairs.isNotEmpty()) {
			appendLine()
			appendLine("## Repair attempts")
			run.repairs.forEach { appendLine("- ${it.taskId}: ${it.summary.ifBlank { "no summary" }} - ${if (it.rolledBack) "no effect, rolled back" else if (it.failureAfter == "fixed") "fixed" else "failure changed"}") }
		}
	}
}
