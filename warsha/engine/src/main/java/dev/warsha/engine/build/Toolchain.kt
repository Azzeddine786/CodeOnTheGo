package dev.warsha.engine.build

import java.io.File
import java.util.concurrent.TimeUnit

/** Where the on-device tools live. [aapt2] overrides Google's x86-64 binary with an Android-native one. */
data class Toolchain(
	val javaHome: File,
	val androidSdk: File? = null,
	val aapt2: File? = null,
	val gradle: File? = null,
	val environment: Map<String, String> = emptyMap(),
)

enum class ToolStatus { OK, MISSING, NOT_RUNNABLE }

data class ToolCheck(val tool: String, val status: ToolStatus, val detail: String)

data class ToolchainReport(val checks: List<ToolCheck>) {
	val canBuildJvm get() = ok("jdk")
	val canBuildAndroid get() = ok("jdk") && ok("android-sdk")
	private fun ok(t: String) = checks.any { it.tool == t && it.status == ToolStatus.OK }
}

/** Runs each tool instead of trusting that the file exists: a binary may be present yet blocked or for another CPU. */
object ToolchainProbe {
	fun probe(t: Toolchain): ToolchainReport {
		val checks = ArrayList<ToolCheck>()
		val java = File(t.javaHome, "bin/java")
		checks.add(run("jdk", java, listOf("-version"), t))
		val sdk = t.androidSdk
		checks.add(
			when {
				sdk == null || !sdk.isDirectory -> ToolCheck("android-sdk", ToolStatus.MISSING, sdk?.path ?: "not configured")
				else -> {
					val p = File(sdk, "platforms").list()?.filter { File(sdk, "platforms/$it/android.jar").isFile }.orEmpty().sorted()
					if (p.isEmpty()) ToolCheck("android-sdk", ToolStatus.MISSING, "no platform with android.jar") else ToolCheck("android-sdk", ToolStatus.OK, p.joinToString())
				}
			},
		)
		t.aapt2?.let { checks.add(run("aapt2", it, listOf("version"), t)) }
		return ToolchainReport(checks)
	}

	private fun run(name: String, bin: File, args: List<String>, t: Toolchain): ToolCheck {
		if (!bin.isFile) return ToolCheck(name, ToolStatus.MISSING, bin.path)
		return try {
			val p = ProcessBuilder(listOf(bin.path) + args).redirectErrorStream(true).apply { environment().putAll(t.environment) }.start()
			val text = p.inputStream.bufferedReader().readText()
			if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); return ToolCheck(name, ToolStatus.NOT_RUNNABLE, "timed out") }
			val line = text.lines().firstOrNull { "version" in it.lowercase() } ?: text.lines().first()
			if (p.exitValue() == 0) ToolCheck(name, ToolStatus.OK, line.trim()) else ToolCheck(name, ToolStatus.NOT_RUNNABLE, "exit ${p.exitValue()}: ${line.trim()}")
		} catch (e: java.io.IOException) {
			ToolCheck(name, ToolStatus.NOT_RUNNABLE, e.message ?: "cannot execute")
		}
	}
}
