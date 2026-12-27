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
import dev.warsha.engine.build.BuildRequest
import dev.warsha.engine.build.BuildResult
import dev.warsha.engine.build.BuildUnavailableException
import org.appdevforall.codeonthego.projects.builder.BuildService
import org.appdevforall.codeonthego.services.ToolingServerNotStartedException
import org.appdevforall.codeonthego.tooling.api.messages.BuildId
import org.appdevforall.codeonthego.tooling.api.messages.BuildRunType
import org.appdevforall.codeonthego.tooling.api.messages.InitializeProjectParams
import org.appdevforall.codeonthego.tooling.api.messages.TaskExecutionMessage
import org.appdevforall.codeonthego.tooling.api.messages.result.BuildCancellationRequestResult
import org.appdevforall.codeonthego.tooling.api.messages.result.InitializeResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult
import org.appdevforall.codeonthego.tooling.api.messages.result.TaskExecutionResult.Failure
import org.appdevforall.codeonthego.tooling.api.models.ToolingServerMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

/** The rules the IDE's single build slot imposes on Warsha's builds. */
class WarshaBuildExecutorTest {
	private val service = FakeBuildService()
	private val cancel = CancelToken()
	private val lines = mutableListOf<String>()
	private var projectOpen = true
	private var saves = 0
	private var listener: ((String) -> Unit)? = null

	private fun build(
		timeoutMs: Long = 10_000,
		stopGraceMs: Long = 10_000,
	): BuildResult =
		WarshaBuildExecutor(
			service = service,
			asInternalBuild = { onLine, build ->
				listener = onLine
				try {
					build()
				} finally {
					listener = null
				}
			},
			isProjectOpen = { projectOpen },
			saveEditors = { saves++ },
			stopGraceMs = stopGraceMs,
		).build(BuildRequest(File("/p"), listOf(":app:assembleDebug"), timeoutMs = timeoutMs), cancel) { lines += it }

	@Test
	fun `saves the editors, runs the tasks and keeps the output`() {
		service.onExecute = {
			listener!!("BUILD SUCCESSFUL")
			TaskExecutionResult.SUCCESS
		}
		val result = build()
		assertTrue(result.success)
		assertEquals(1, saves)
		assertEquals(listOf(":app:assembleDebug"), service.executed.single().tasks)
		assertEquals(listOf("BUILD SUCCESSFUL"), lines)
	}

	@Test
	fun `a null result is a failed build with its diagnostics`() {
		service.onExecute = {
			listener!!("e: file:///p/A.kt:3:5 Unresolved reference: foo")
			null
		}
		val result = build()
		assertFalse(result.success)
		assertTrue(result.diagnostics.any { it.message.contains("Unresolved reference") })
	}

	@Test
	fun `waits for a build that is not ours without cancelling it`() {
		service.busy = true
		thread {
			Thread.sleep(500)
			service.busy = false
		}
		assertTrue(build().success)
		assertEquals(0, service.cancellations)
	}

	@Test
	fun `tries again when the slot is lost at the last moment`() {
		var first = true
		service.onExecute = {
			if (first) {
				first = false
				TaskExecutionResult(false, Failure.BUILD_IN_PROGRESS)
			} else {
				TaskExecutionResult.SUCCESS
			}
		}
		assertTrue(build().success)
		assertEquals(2, service.executed.size)
	}

	@Test
	fun `cancelling stops our build only`() {
		service.hold = true
		thread {
			Thread.sleep(300)
			cancel.cancel()
		}
		val result = build()
		assertTrue(result.cancelled)
		assertEquals(1, service.cancellations)
	}

	@Test
	fun `never cancels while someone else holds the slot`() {
		service.hold = true
		service.slotOwner = BuildId("editor", 7, BuildRunType.TaskRun)
		cancel.cancelLater()
		assertThrows(BuildUnavailableException::class.java) { build(stopGraceMs = 600) }
		assertEquals(0, service.cancellations)
	}

	@Test
	fun `a build past its time limit is stopped and says so`() {
		service.hold = true
		val result = build(timeoutMs = 400)
		assertTrue(result.timedOut)
		assertFalse(result.cancelled)
		assertEquals(1, service.cancellations)
	}

	@Test
	fun `trouble with the service is not a build failure to repair`() {
		for (failure in listOf(Failure.PROJECT_NOT_INITIALIZED, Failure.CONNECTION_CLOSED, Failure.BUILD_CANCELLED)) {
			service.onExecute = { TaskExecutionResult(false, failure) }
			assertThrows(BuildUnavailableException::class.java) { build() }
		}
		service.onExecute = { throw ToolingServerNotStartedException() }
		assertThrows(BuildUnavailableException::class.java) { build() }
	}

	@Test
	fun `does not build another project that took the editor`() {
		projectOpen = false
		assertThrows(BuildUnavailableException::class.java) { build() }
		assertTrue(service.executed.isEmpty())
	}

	private fun CancelToken.cancelLater() {
		thread {
			Thread.sleep(200)
			cancel()
		}
	}
}

private class FakeBuildService : BuildService {
	@Volatile var busy = false
	var hold = false
	var slotOwner: BuildId? = null
	var onExecute: () -> TaskExecutionResult? = { TaskExecutionResult.SUCCESS }
	val executed = mutableListOf<TaskExecutionMessage>()
	var cancellations = 0
	private var running: CompletableFuture<TaskExecutionResult>? = null
	private var ids = 0L

	override val isBuildInProgress get() = busy
	override val currentBuildId get() = slotOwner ?: executed.lastOrNull()?.buildId

	override fun isToolingServerStarted() = true

	override fun nextBuildId(runType: BuildRunType) = BuildId("warsha", ++ids, runType)

	override fun executeTasks(message: TaskExecutionMessage): CompletableFuture<TaskExecutionResult> {
		executed += message
		val future = CompletableFuture<TaskExecutionResult>()
		running = future
		if (!hold) future.complete(onExecute())
		return future
	}

	override fun cancelCurrentBuild(): CompletableFuture<BuildCancellationRequestResult> {
		cancellations++
		running?.complete(TaskExecutionResult(false, Failure.BUILD_CANCELLED))
		return CompletableFuture.completedFuture(BuildCancellationRequestResult(true))
	}

	override fun metadata(): CompletableFuture<ToolingServerMetadata> = error("not used")

	override fun initializeProject(params: InitializeProjectParams): CompletableFuture<InitializeResult> = error("not used")

	override fun executeTasks(tasks: List<String>): CompletableFuture<TaskExecutionResult> = error("not used")
}
