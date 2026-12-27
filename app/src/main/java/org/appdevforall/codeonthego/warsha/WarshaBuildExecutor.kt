/*
 *  This file is part of Warsha, a modified version of Code on the Go (2026-12-27).
 *
 *  Warsha is free software: you can redistribute it and/or modify it under the terms of the GNU
 *  General Public License as published by the Free Software Foundation, either version 3 of the
 *  License, or (at your option) any later version. It comes WITHOUT ANY WARRANTY; see the GNU
 *  General Public License for more details: <https://www.gnu.org/licenses/>.
 */

package org.appdevforall.codeonthego.warsha

import dev.warsha.engine.CancelToken
import dev.warsha.engine.build.BuildExecutor
import dev.warsha.engine.build.BuildRequest
import dev.warsha.engine.build.BuildResult
import dev.warsha.engine.build.BuildUnavailableException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.services.ToolingServerNotStartedException
import org.appdevforall.codeonthego.tooling.api.messages.BuildRunType
import org.appdevforall.codeonthego.tooling.api.messages.TaskExecutionMessage
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure
import java.util.concurrent.ExecutionException

private const val POLL_MS = 200L

internal fun now() = System.nanoTime() / 1_000_000

/** Waits for a sync or the user's own build to end; there is one Gradle build at a time. False once [deadline] has passed. */
internal suspend fun BuildService.awaitFreeSlot(
	deadline: Long,
	cancel: CancelToken,
): Boolean {
	while (isBuildInProgress) {
		cancel.check()
		if (now() > deadline) return false
		delay(POLL_MS)
	}
	cancel.check()
	return true
}

/**
 * Runs agent and build-center builds through the IDE's own Gradle service, as internal builds: the
 * editor's Run button and build sheet stay out of it.
 *
 * Blocks its caller, which is always a Warsha worker thread.
 */
internal class WarshaBuildExecutor(
	private val service: BuildService,
	/** GradleBuildService.withInternalBuild. */
	private val asInternalBuild: suspend (onLine: (String) -> Unit, build: suspend () -> TaskExecutionResult?) -> TaskExecutionResult?,
	private val isProjectOpen: () -> Boolean,
	private val saveEditors: suspend () -> Unit,
	private val stopGraceMs: Long = 60_000L,
) : BuildExecutor {
	override fun build(
		request: BuildRequest,
		cancel: CancelToken,
		onLine: (String) -> Unit,
	): BuildResult =
		runBlocking(Dispatchers.IO) {
			val deadline = now() + request.timeoutMs
			// As the Run button does. What the user typed is part of what they expect to be built.
			saveEditors()
			var result: BuildResult? = null
			while (result == null) {
				if (!service.awaitFreeSlot(deadline, cancel)) throw BuildUnavailableException("Another build did not finish in time")
				result = runOnce(request, cancel, deadline, onLine)
			}
			result
		}

	/** Null when another build took the slot between the check and the start. */
	private suspend fun runOnce(
		request: BuildRequest,
		cancel: CancelToken,
		deadline: Long,
		onLine: (String) -> Unit,
	): BuildResult? {
		if (!isProjectOpen()) throw BuildUnavailableException("The project is not open in the editor")
		val id = service.nextBuildId(BuildRunType.TaskRun)
		val lines = ArrayDeque<String>()
		val started = now()
		var timedOut = false
		var stopRequested = false
		val record = { line: String ->
			synchronized(lines) {
				if (lines.size >= MAX_LINES) lines.removeFirst()
				lines.addLast(line)
			}
			onLine(line)
		}

		val outcome: TaskExecutionResult? =
			try {
				asInternalBuild(record) {
					val future = service.executeTasks(TaskExecutionMessage(tasks = request.tasks, buildId = id))
					var giveUpAt = Long.MAX_VALUE
					while (!future.isDone) {
						timedOut = timedOut || (!cancel.isCancelled && now() > deadline)
						if ((cancel.isCancelled || timedOut) && giveUpAt == Long.MAX_VALUE) giveUpAt = now() + stopGraceMs
						if (now() > giveUpAt) throw BuildUnavailableException("The build service did not stop the build")
						// The device has a single cancellation token, so this must never end a build that
						// somebody else started.
						if (!stopRequested && (cancel.isCancelled || timedOut) && service.currentBuildId == id) {
							stopRequested = true
							service.cancelCurrentBuild()
						}
						delay(POLL_MS)
					}
					future.get()
				}
			} catch (e: ToolingServerNotStartedException) {
				throw BuildUnavailableException("The build service is not running")
			} catch (e: ExecutionException) {
				throw BuildUnavailableException("The build service stopped: ${e.cause?.message}")
			}

		when (outcome?.failure) {
			Failure.BUILD_IN_PROGRESS -> return null
			in NOT_ABOUT_THE_CODE -> throw BuildUnavailableException("The project is not ready to build (${outcome?.failure})")
			Failure.BUILD_CANCELLED -> if (!stopRequested) throw BuildUnavailableException("The build was stopped from the editor")
			else -> Unit
		}
		return BuildResult.fromOutput(
			// The service reports a failed build as null, see GradleBuildService.markBuildAsFinished.
			success = outcome?.isSuccessful == true,
			lines = synchronized(lines) { lines.toList() },
			durationMs = now() - started,
			cancelled = stopRequested && !timedOut,
			timedOut = timedOut,
		)
	}

	private companion object {
		const val MAX_LINES = 4000

		/** Failures of the service or of an unsynced project. Agents must not try to repair code for these. */
		val NOT_ABOUT_THE_CODE =
			setOf(
				Failure.PROJECT_NOT_FOUND,
				Failure.PROJECT_NOT_INITIALIZED,
				Failure.PROJECT_NOT_DIRECTORY,
				Failure.PROJECT_DIRECTORY_INACCESSIBLE,
				Failure.CONNECTION_ERROR,
				Failure.CONNECTION_CLOSED,
			)
	}
}
