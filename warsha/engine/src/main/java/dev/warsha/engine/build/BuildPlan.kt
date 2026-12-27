package dev.warsha.engine.build

import java.io.File
import java.util.Locale

enum class BuildGoal(val release: Boolean, val bundle: Boolean, val sign: Boolean) {
	DEBUG_APK(false, false, false),
	RELEASE_APK_UNSIGNED(true, false, false),
	RELEASE_APK_SIGNED(true, false, true),
	DEBUG_AAB(false, true, false),
	RELEASE_AAB_UNSIGNED(true, true, false),
	RELEASE_AAB_SIGNED(true, true, true),
}

/** @property buildDir where Gradle writes this module's output; the IDE may keep it outside the project folder. */
data class AppModule(val path: String, val buildDir: File, val variants: List<String>, val selectedVariant: String)

/** Maps what the user asks for to Gradle tasks and back to the files those tasks produce. */
object BuildPlan {
	/** The selected flavor with the build type [goal] needs, so choosing "freeDebug" releases "freeRelease". */
	fun variantFor(release: Boolean, module: AppModule): String {
		val type = if (release) "release" else "debug"
		if (module.selectedVariant.endsWith(type, true)) return module.selectedVariant
		val flavor = module.selectedVariant.replace(Regex("(debug|release)$", RegexOption.IGNORE_CASE), "")
		return module.variants.firstOrNull { it.equals(flavor + type, true) }
			?: module.variants.firstOrNull { it.endsWith(type, true) }
			?: throw IllegalArgumentException("${module.path} has no $type variant")
	}

	fun tasks(goal: BuildGoal, module: AppModule, clean: Boolean = false): List<String> =
		(if (clean) listOf("clean") else emptyList()) + task(module, (if (goal.bundle) "bundle" else "assemble") + capital(variantFor(goal.release, module)))

	fun unitTestTask(module: AppModule): String = task(module, "test${capital(variantFor(false, module))}UnitTest")

	/** What agents verify their work with: the selected app builds and its unit tests pass. */
	fun verification(module: AppModule): List<String> = tasks(BuildGoal.DEBUG_APK, module) + unitTestTask(module)

	/**
	 * Output files of [goal], newest first. AGP lays APKs out as apk/<flavor>/<buildType>/ and bundles as
	 * bundle/<variant>/. Timestamps cannot be used instead: an up-to-date build rewrites nothing.
	 */
	fun outputs(goal: BuildGoal, module: AppModule): List<File> {
		val base = File(module.buildDir, if (goal.bundle) "outputs/bundle" else "outputs/apk")
		val variant = variantFor(goal.release, module)
		return base.walkTopDown().filter { it.isFile && it.extension == (if (goal.bundle) "aab" else "apk") }
			.filter { it.parentFile.relativeTo(base).invariantSeparatorsPath.replace("/", "").equals(variant, true) }
			.sortedByDescending { it.lastModified() }.toList()
	}

	fun testReports(module: AppModule): File = File(module.buildDir, "test-results/test${capital(variantFor(false, module))}UnitTest")

	private fun task(module: AppModule, name: String) = if (module.path == ":") ":$name" else "${module.path}:$name"
	private fun capital(s: String) = s.replaceFirstChar { it.titlecase(Locale.ROOT) }
}
