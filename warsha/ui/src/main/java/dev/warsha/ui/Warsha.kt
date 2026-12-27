package dev.warsha.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import dev.warsha.engine.agents.IdeHooks
import dev.warsha.engine.agents.RunStatus
import dev.warsha.engine.agents.RunStore
import dev.warsha.engine.build.AppModule
import dev.warsha.engine.build.Toolchain
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Everything the Warsha screens need from the IDE around them. Methods without a note may be called from any thread. */
interface IdeHost {
	/** Main thread, before the activity is created. */
	fun applyTheme(activity: Activity)

	/** Root of the project open in the editor. */
	fun openProject(): File?

	/** Application modules of the open project, empty until its first sync has ended. */
	fun appModules(): List<AppModule>

	fun hooks(projectDir: File): IdeHooks

	/** The IDE's own JDK, SDK and AAPT2, with the environment they need to start. */
	fun toolchain(): Toolchain

	/** Main thread. */
	fun shareFile(from: Activity, file: File)
	fun openEditor(from: Activity)
	fun openTerminal(from: Activity)
	fun openAppLogs(from: Activity)
}

/** Process-wide state. [install] runs in Application.onCreate, before any screen, service or worker can ask for it. */
object Warsha {
	lateinit var host: IdeHost
		private set
	lateinit var settings: Settings
		private set
	lateinit var store: RunStore
		private set
	val io: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "warsha-io").apply { isDaemon = true } }
	private lateinit var app: Application
	private var visible = 0
	private var opened = false

	fun install(application: Application, ideHost: IdeHost) {
		app = application
		host = ideHost
		settings = Settings(application)
		// The folder is resolved on first use: files are not reachable before the phone is unlocked for the first time.
		store = RunStore { File(application.filesDir, "warsha/runs") }
		// Fails before the first unlock after a reboot; the settings then load when they are first needed.
		io.execute { runCatching { settings.load() } }
		application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
			override fun onActivityStarted(a: Activity) { visible++ }
			override fun onActivityStopped(a: Activity) {
				// Without permission to run in the background, work stops at a checkpoint when the app is left.
				if (--visible == 0) io.execute { if (!settings.background) AgentService.current?.pause() }
			}
			override fun onActivityCreated(a: Activity, b: Bundle?) {
				if (opened) return
				opened = true
				// A new process. Android often drops a killed service instead of restarting it.
				io.execute { runCatching { if (AgentService.current == null && store.interrupted().isNotEmpty()) AgentService.resumeInterrupted(app) } }
			}
			override fun onActivityResumed(a: Activity) = Unit
			override fun onActivityPaused(a: Activity) = Unit
			override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
			override fun onActivityDestroyed(a: Activity) = Unit
		})
	}

	/** The project finished syncing, so runs that were waiting for a build can go on. */
	fun projectReady() = io.execute {
		val dir = host.openProject()?.path ?: return@execute
		store.list().filter { it.status == RunStatus.WAITING_BUILD && it.config.projectDir == dir }.forEach { AgentService.run(app, it.id) }
	}
}
