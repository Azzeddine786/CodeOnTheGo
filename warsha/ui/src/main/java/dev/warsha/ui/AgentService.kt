package dev.warsha.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import dev.warsha.engine.agents.RunState
import dev.warsha.engine.agents.RunStatus
import dev.warsha.engine.agents.Supervisor
import dev.warsha.engine.agents.TaskStatus
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs agent work in the foreground, one run at a time and the rest queued. All state is on disk, so when the
 * system kills the process, a sticky restart, [ResumeWorker] or opening the app continues from the last checkpoint.
 */
class AgentService : Service() {
	private val worker = Executors.newSingleThreadExecutor()
	private val queue = Collections.synchronizedSet(LinkedHashSet<String>())
	private var lastNotice = 0L
	@Volatile private var lastStart = 0

	override fun onBind(intent: Intent?): IBinder? = null

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
		// Must come first: the system stops an app whose service does not go to the foreground in time.
		startForeground(PROGRESS_ID, progress(current?.run))
		lastStart = startId
		when (intent?.action) {
			ACTION_PAUSE -> { current?.pause(); if (current == null && queue.isEmpty()) finishService() }
			ACTION_RUN -> enqueue(intent.getStringExtra(EXTRA_RUN)!!)
			else -> worker.execute {
				for (run in Warsha.store.interrupted()) {
					val goOn = run.mayRestart()
					if (!goOn) { run.status = RunStatus.PAUSED; run.note = getString(R.string.warsha_killed_repeatedly) }
					Warsha.store.save(run)
					if (goOn) enqueue(run.id) else attention(run, run.note)
				}
				if (queue.isEmpty()) finishService()
			}
		}
		return START_STICKY
	}

	private fun enqueue(id: String) {
		// While a run is active a second request for it is still useful: it picks up a review made at the last moment.
		queue.add(id)
		worker.execute { if (queue.remove(id)) drive(id); if (queue.isEmpty()) finishService() }
	}

	private fun drive(id: String) {
		val run = Warsha.store.load(id) ?: return
		if (run.status.terminal) return
		val models = Warsha.settings.models()
		if (models == null) { attention(run, getString(R.string.warsha_need_provider)); return }
		val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "warsha:agents")
		lock.acquire(MAX_AWAKE_MS)
		ResumeWorker.schedule(this, WATCHDOG_MS)
		val status = try {
			val s = Supervisor(Warsha.store, run, models, Warsha.host.hooks(File(run.config.projectDir)), ::online, onUpdate = ::publish)
			current = s
			s.execute()
		} catch (e: Exception) {
			run.status = RunStatus.PAUSED
			run.note = e.message ?: e.javaClass.simpleName
			Warsha.store.save(run)
			RunStatus.PAUSED
		} finally {
			current = null
			if (lock.isHeld) lock.release()
		}
		ResumeWorker.cancel(this)
		listeners.forEach { it(run) }
		when (status) {
			RunStatus.WAITING_NETWORK -> ResumeWorker.schedule(this, 0)
			RunStatus.PAUSED, RunStatus.CANCELLED -> Unit
			else -> attention(run, label(status))
		}
	}

	private fun online(): Boolean {
		val cm = getSystemService(ConnectivityManager::class.java)
		if (Warsha.settings.isLocal) return true
		return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
	}

	private fun publish(run: RunState) {
		listeners.forEach { it(run) }
		val now = SystemClock.elapsedRealtime()
		// Android drops notifications that are updated too often.
		if (now - lastNotice < 1000) return
		lastNotice = now
		getSystemService(NotificationManager::class.java).notify(PROGRESS_ID, progress(run))
	}

	private fun progress(run: RunState?): Notification {
		channels()
		val active = run?.tasks?.firstOrNull { it.status == TaskStatus.RUNNING }
		val b = Notification.Builder(this, CHANNEL_PROGRESS).setSmallIcon(R.drawable.warsha_ic_stat).setOngoing(true).setOnlyAlertOnce(true)
			.setContentTitle(run?.config?.goal?.lines()?.first() ?: getString(R.string.warsha_agents))
			.setContentText(active?.let { "${it.title}: ${it.currentAction}" } ?: getString(R.string.warsha_st_RUNNING))
			.setContentIntent(open(run))
			.addAction(Notification.Action.Builder(null, getString(R.string.warsha_pause), PendingIntent.getService(this, 1, Intent(this, AgentService::class.java).setAction(ACTION_PAUSE), FLAGS)).build())
		run?.progress?.let { (d, n) -> b.setProgress(n, d, false) }
		return b.build()
	}

	private fun attention(run: RunState, text: String) {
		channels()
		val n = Notification.Builder(this, CHANNEL_ATTENTION).setSmallIcon(R.drawable.warsha_ic_stat).setAutoCancel(true)
			.setContentTitle(text).setContentText(run.config.goal.lines().first()).setContentIntent(open(run)).build()
		getSystemService(NotificationManager::class.java).notify(run.id.hashCode(), n)
	}

	private fun open(run: RunState?): PendingIntent {
		val i = if (run == null) Intent(this, HubActivity::class.java)
		else Intent(this, AgentsActivity::class.java).putExtra(AgentsActivity.EXTRA_PROJECT, run.config.projectDir).putExtra(EXTRA_RUN, run.id)
		return PendingIntent.getActivity(this, run?.id.hashCode(), i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), FLAGS)
	}

	private fun channels() = getSystemService(NotificationManager::class.java).createNotificationChannels(
		listOf(
			NotificationChannel(CHANNEL_PROGRESS, getString(R.string.warsha_notif_channel), NotificationManager.IMPORTANCE_LOW),
			NotificationChannel(CHANNEL_ATTENTION, getString(R.string.warsha_notif_channel_attention), NotificationManager.IMPORTANCE_DEFAULT),
		),
	)

	/** Passing the start id keeps the service alive when a new request arrived meanwhile; a plain stopSelf() would crash the app then. */
	private fun finishService() { if (stopSelfResult(lastStart)) @Suppress("DEPRECATION") stopForeground(true) }

	override fun onDestroy() { current?.pause(); worker.shutdown(); super.onDestroy() }

	companion object {
		const val EXTRA_RUN = "run"
		private const val ACTION_RUN = "run"
		private const val ACTION_PAUSE = "pause"
		private const val ACTION_RESUME = "resume"
		private const val CHANNEL_PROGRESS = "warsha.progress"
		private const val CHANNEL_ATTENTION = "warsha.attention"
		// Out of the way of the terminal, which numbers its notifications from 1.
		private const val PROGRESS_ID = 0x57415253
		private const val MAX_AWAKE_MS = 6 * 3600_000L
		internal const val WATCHDOG_MS = 5 * 60_000L
		private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

		/** The run being executed in this process, if any. */
		@Volatile var current: Supervisor? = null
			private set
		val listeners = CopyOnWriteArraySet<(RunState) -> Unit>()

		fun run(c: Context, runId: String) { c.startForegroundService(Intent(c, AgentService::class.java).setAction(ACTION_RUN).putExtra(EXTRA_RUN, runId)) }
		fun resumeInterrupted(c: Context) { c.startForegroundService(Intent(c, AgentService::class.java).setAction(ACTION_RESUME)) }

		/** The live state when the run is active, otherwise the last checkpoint. Reads the disk. */
		fun state(runId: String): RunState? = current?.run?.takeIf { it.id == runId } ?: Warsha.store.load(runId)
	}
}

/**
 * Restarts interrupted runs when the network returns, after a reboot, or when the process died and the sticky
 * restart did not happen. WorkManager rather than JobScheduler: the IDE already uses it, and the two would fight over
 * job ids. Starting a foreground service from here relies on targetSdk 28; at 31 or higher Android refuses it.
 */
class ResumeWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
	override fun doWork(): Result {
		if (AgentService.current != null) schedule(applicationContext, AgentService.WATCHDOG_MS)
		else if (Warsha.settings.background && Warsha.store.interrupted().isNotEmpty()) AgentService.resumeInterrupted(applicationContext)
		return Result.success()
	}

	companion object {
		private const val NAME = "warsha-resume"

		fun schedule(c: Context, delayMs: Long) {
			val request = OneTimeWorkRequest.Builder(ResumeWorker::class.java)
				.setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
				.setInitialDelay(delayMs, TimeUnit.MILLISECONDS).build()
			WorkManager.getInstance(c).enqueueUniqueWork(NAME, ExistingWorkPolicy.REPLACE, request)
		}

		fun cancel(c: Context) { WorkManager.getInstance(c).cancelUniqueWork(NAME) }
	}
}
