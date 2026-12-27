package dev.warsha.engine.agents

import dev.warsha.engine.CancelToken
import dev.warsha.engine.artifact.ArtifactInspector
import dev.warsha.engine.build.BuildExecutor
import java.io.File

data class AppRun(val started: Boolean, val message: String)

/** What the surrounding IDE offers to a run. Every method may be called from any agent thread. */
interface IdeHooks {
	/** Null when nothing can be built right now, for example because the project is not open in the editor. */
	fun builder(): BuildExecutor?

	/** Whether a missing [builder] can still appear. A run then waits for it instead of finishing unverified. */
	val canBuildLater: Boolean get() = false

	/** Writes the editor's unsaved text of [file] to disk, so an agent never works on an outdated copy. */
	fun flush(file: File) = Unit

	/** [change] reached [file]; the editor, file tree and language servers can catch up. */
	fun changed(file: File, change: FileChange) = Unit

	/** Built APKs and bundles of [projectDir], newest first. */
	fun outputs(projectDir: File): List<File> = ArtifactInspector.findOutputs(projectDir)

	val canRunApp: Boolean get() = false

	/** Builds, installs and launches the app. The user confirms the installation, so this can take minutes. */
	fun runApp(cancel: CancelToken): AppRun = AppRun(false, "Not supported here")

	/** Recent log of the app under development, or null when none was received. */
	fun appLog(): String? = null

	companion object {
		fun of(builder: BuildExecutor?): IdeHooks = object : IdeHooks { override fun builder() = builder }
	}
}
