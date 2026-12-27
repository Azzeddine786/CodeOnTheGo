/*
 *  This file is part of Warsha, a modified version of Code on the Go (2026-12-27).
 *
 *  Warsha is free software: you can redistribute it and/or modify it under the terms of the GNU
 *  General Public License as published by the Free Software Foundation, either version 3 of the
 *  License, or (at your option) any later version. It comes WITHOUT ANY WARRANTY; see the GNU
 *  General Public License for more details: <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.warsha

import android.app.Activity
import android.app.Application
import android.content.Intent
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import dev.warsha.engine.CancelToken
import dev.warsha.engine.agents.AppRun
import dev.warsha.engine.agents.ChangeKind
import dev.warsha.engine.agents.FileChange
import dev.warsha.engine.agents.IdeHooks
import dev.warsha.engine.artifact.ArtifactInspector
import dev.warsha.engine.build.AppModule
import dev.warsha.engine.build.BuildExecutor
import dev.warsha.engine.build.Toolchain
import dev.warsha.ui.IdeHost
import dev.warsha.ui.Warsha
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.appdevforall.codeonthego.activities.TerminalActivity
import org.appdevforall.codeonthego.activities.editor.EditorActivityKt
import org.appdevforall.codeonthego.activities.editor.EditorHandlerActivity
import org.appdevforall.codeonthego.adapters.EditorBottomSheetTabAdapter
import org.appdevforall.codeonthego.api.ActionContextProvider
import org.appdevforall.codeonthego.api.IDEApiFacade
import org.appdevforall.codeonthego.api.LogsProvider
import org.appdevforall.codeonthego.eventbus.events.file.FileCreationEvent
import org.appdevforall.codeonthego.eventbus.events.file.FileDeletionEvent
import org.appdevforall.codeonthego.eventbus.events.project.ProjectInitializedEvent
import org.appdevforall.codeonthego.events.ListProjectFilesRequestEvent
import org.appdevforall.codeonthego.lookup.Lookup
import org.appdevforall.codeonthego.models.EditorIntentExtras
import org.appdevforall.codeonthego.plugins.services.LogQuery
import org.appdevforall.codeonthego.plugins.services.LogSource
import org.appdevforall.codeonthego.projects.IProjectManager
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.projects.models.buildDir
import org.appdevforall.codeonthego.services.builder.BuildOutputLocation
import org.appdevforall.codeonthego.services.builder.GradleBuildService
import org.appdevforall.codeonthego.ui.themes.IThemeManager
import org.appdevforall.codeonthego.utils.Environment
import org.appdevforall.codeonthego.utils.IntentUtils
import org.appdevforall.codeonthego.utils.applyMultiWindowFlags
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import java.io.File

/** Connects Warsha to the IDE. This package is the only code that knows both sides. */
class WarshaIdeHost private constructor(
	private val app: Application,
) : IdeHost {
	companion object {
		private const val RUN_APP_TIMEOUT_MS = 10 * 60_000L
		private const val POLL_MS = 200L

		private lateinit var host: WarshaIdeHost

		/** Call from Application.onCreate: a restarted service or worker may need the host before any screen exists. */
		fun install(app: Application) {
			host = WarshaIdeHost(app)
			Warsha.install(app, host)
		}

		/** Call once the default event bus is in place; startup replaces it after Application.onCreate. */
		fun listen() = EventBus.getDefault().register(host)
	}

	@Subscribe(threadMode = ThreadMode.BACKGROUND)
	fun onProjectInitialized(
		@Suppress("UNUSED_PARAMETER") event: ProjectInitializedEvent,
	) {
		Warsha.projectReady()
	}

	override fun applyTheme(activity: Activity) = IThemeManager.getInstance().applyTheme(activity)

	/** The path outlives the editor in the project manager, so a live editor is part of the answer. */
	override fun openProject(): File? {
		ActionContextProvider.getLiveActivity() ?: return null
		return IProjectManager
			.getInstance()
			.projectDirPath
			.takeIf { it.isNotBlank() }
			?.let(::File)
	}

	override fun appModules(): List<AppModule> {
		if (openProject() == null) return emptyList()
		val manager = IProjectManager.getInstance()
		if (manager.workspace == null) return emptyList()
		val variants = manager.androidBuildVariants
		return manager.getAndroidAppModules().mapNotNull { module ->
			variants[module.path]?.let { AppModule(module.path, module.buildDir, it.buildVariants, it.selectedVariant) }
		}
	}

	override fun toolchain(): Toolchain =
		Toolchain(
			javaHome = Environment.JAVA_HOME,
			androidSdk = Environment.ANDROID_HOME,
			aapt2 = Environment.AAPT2,
			environment = TermuxShellEnvironment().getEnvironment(app, false),
		)

	override fun shareFile(
		from: Activity,
		file: File,
	) = IntentUtils.shareFile(from, file, "application/octet-stream")

	override fun openEditor(from: Activity) {
		val path = openProject()?.path ?: return
		// Same path twice tells the running editor that this is not a project switch.
		from.startActivity(
			Intent(from, EditorActivityKt::class.java)
				.putExtra(EditorIntentExtras.EXTRA_PROJECT_PATH, path)
				.putExtra(EditorIntentExtras.EXTRA_PREVIOUS_PROJECT_PATH, path)
				.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
		)
	}

	override fun openAppLogs(from: Activity) {
		val editor = ActionContextProvider.getLiveActivity() ?: return
		editor.bottomSheetViewModel.setSheetState(BottomSheetBehavior.STATE_EXPANDED, EditorBottomSheetTabAdapter.TAB_APPLICATION_LOGS)
		openEditor(from)
	}

	override fun openTerminal(from: Activity) {
		val intent = Intent(from, TerminalActivity::class.java)
		openProject()?.let { intent.putExtra(TERMUX_ACTIVITY.EXTRA_SESSION_WORKING_DIR, it.path) }
		from.startActivity(intent.applyMultiWindowFlags(from))
	}

	override fun hooks(projectDir: File): IdeHooks = Hooks(projectDir)

	private inner class Hooks(
		private val projectDir: File,
	) : IdeHooks {
		private val root = projectDir.canonicalFile

		private fun isOpen() = openProject()?.canonicalFile == root

		private fun buildService() = Lookup.getDefault().lookup(BuildService.KEY_BUILD_SERVICE) as? GradleBuildService

		override val canBuildLater = true

		override fun builder(): BuildExecutor? {
			if (!isOpen() || IProjectManager.getInstance().workspace == null) return null
			val service = buildService() ?: return null
			if (!service.isToolingServerStarted()) return null
			return WarshaBuildExecutor(
				service = service,
				asInternalBuild = { onLine, build -> service.withInternalBuild(onLine, build) },
				isProjectOpen = ::isOpen,
				saveEditors = {
					ActionContextProvider.getLiveActivity()?.saveAll(
						notify = false,
						requestSync = false,
						processResources = false,
						progressConsumer = null,
					)
				},
			)
		}

		/** [file] is canonical, while tabs keep the path they were opened with. */
		private fun openTab(
			editor: EditorHandlerActivity,
			file: File,
		): File? = editor.editorViewModel.getOpenedFiles().toList().firstOrNull { it.name == file.name && it.canonicalFile == file }

		override fun flush(file: File) {
			val editor = ActionContextProvider.getLiveActivity() ?: return
			val tab = openTab(editor, file) ?: return
			runBlocking {
				val dirty = withContext(Dispatchers.Main) { editor.getEditorForFile(tab)?.isModified == true }
				if (dirty) editor.saveFileResult(tab)
			}
		}

		override fun changed(
			file: File,
			change: FileChange,
		) {
			when (change.kind) {
				ChangeKind.CREATE -> EventBus.getDefault().post(FileCreationEvent(file))
				ChangeKind.DELETE -> EventBus.getDefault().post(FileDeletionEvent(file))
				ChangeKind.MODIFY -> Unit
			}
			if (change.kind != ChangeKind.MODIFY) EventBus.getDefault().post(ListProjectFilesRequestEvent())
			val editor = ActionContextProvider.getLiveActivity() ?: return
			val tab = openTab(editor, file)
			runBlocking {
				if (tab != null && change.kind != ChangeKind.DELETE) editor.reloadFromDisk(tab)
				if (file.name.endsWith(".gradle") || file.name.endsWith(".gradle.kts")) {
					withContext(Dispatchers.Main) { editor.editorViewModel.isSyncNeeded = true }
				}
			}
		}

		override fun outputs(projectDir: File): List<File> =
			listOf(BuildOutputLocation.treeFor(app.noBackupFilesDir, projectDir), projectDir)
				.filter { it.isDirectory }
				.flatMap(ArtifactInspector::findOutputs)
				.sortedByDescending { it.lastModified() }

		override val canRunApp = true

		override fun runApp(cancel: CancelToken): AppRun =
			runBlocking {
				val deadline = now() + RUN_APP_TIMEOUT_MS
				// During a user's build the Run action means "cancel it".
				if (!isOpen() || buildService()?.awaitFreeSlot(deadline, cancel) != true) {
					return@runBlocking AppRun(false, "The editor is not ready to run the app")
				}
				val launch = async(Dispatchers.Default) { IDEApiFacade.runApp() }
				while (launch.isActive && !cancel.isCancelled && now() < deadline) delay(POLL_MS)
				if (launch.isActive) {
					launch.cancel()
					return@runBlocking AppRun(false, "The app was not launched in time. The editor must be on screen and the installation confirmed.")
				}
				launch.await().let { AppRun(it.success, it.message) }
			}

		override fun appLog(): String? =
			LogsProvider
				.read(LogSource.APP, LogQuery(maxLines = 300))
				.entries
				.joinToString("\n") { it.text }
				.takeIf { it.isNotBlank() }
	}
}
