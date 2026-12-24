package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.ActionResult
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.CloudPlanResult
import com.skydive.mobile.core.model.CloudPlanner
import com.skydive.mobile.core.model.DeviceDriver
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentSessionControllerTest {

    private class FakeDeviceDriver(
        var snapshotToReturn: ScreenSnapshot = defaultSnapshot(),
    ) : DeviceDriver {
        val executedActions = mutableListOf<UiAction>()
        val guideHighlights = mutableListOf<Triple<UiRect, String, String>>()
        val dryRunPreviews = mutableListOf<Pair<UiRect, String>>()
        val spokenMessages = mutableListOf<String>()
        var abortCount = 0
        var clearOverlayCount = 0
        var captureSnapshotException: Throwable? = null
        var executeActionException: Throwable? = null

        override suspend fun captureSnapshot(includeScreenshot: Boolean): ScreenSnapshot {
            captureSnapshotException?.let { throw it }
            return snapshotToReturn
        }

        override suspend fun executeAction(action: UiAction): ActionResult {
            executeActionException?.let { throw it }
            executedActions += action
            return ActionResult(succeeded = true, message = "Executed ${action.intentReason}", dispatchMs = 18L)
        }

        override fun showGuideHighlight(bounds: UiRect, label: String, spokenHint: String) {
            guideHighlights += Triple(bounds, label, spokenHint)
        }

        override fun showDryRunPreview(bounds: UiRect, label: String) {
            dryRunPreviews += bounds to label
        }

        override fun clearOverlays() {
            clearOverlayCount++
        }

        override fun speakFeedback(text: String) {
            spokenMessages += text
        }

        override fun abortAllGestures() {
            abortCount++
        }
    }

    private class FakeCloudPlanner(
        var planBlock: suspend (String, ScreenSnapshot, ExecutionMode) -> CloudPlanResult = { _, _, _ ->
            CloudPlanResult(
                action = UiAction.SpeakOnly("Cloud fallback"),
                spokenReply = "Cloud fallback",
                modelId = "gpt-6-luna",
                transportMs = 45L,
                inferenceMs = 210L,
                estimatedCostUsd = 0.001,
            )
        },
    ) : CloudPlanner {
        var callCount = 0

        override suspend fun planNextAction(
            userCommand: String,
            snapshot: ScreenSnapshot,
            mode: ExecutionMode,
            history: List<String>,
        ): CloudPlanResult {
            callCount++
            return planBlock(userCommand, snapshot, mode)
        }
    }

    @Test
    fun executesLocalTapInActModeAndRecordsSixClockMetrics() = runTest {
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        assertEquals(AgentState.Idle, controller.snapshot.value.state)
        controller.wakeListening()
        assertTrue(controller.snapshot.value.state is AgentState.Listening)

        val job = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        job.join()

        assertEquals(0, cloud.callCount)
        assertEquals(1, driver.executedActions.size)
        assertTrue(driver.executedActions.single() is UiAction.Tap)
        assertTrue(controller.snapshot.value.state is AgentState.Listening)
        assertEquals(1, controller.snapshot.value.steps.size)

        val metrics = controller.snapshot.value.lastMetrics
        assertNotNull(metrics)
        assertEquals("LOCAL_TAP", metrics!!.route)
        assertEquals(18L, metrics.t4DispatchMs)
        assertEquals(0.0, metrics.estimatedCostUsd, 0.0001)
    }

    @Test
    fun dryRunModeShowsPreviewAndNeverExecutesActions() = runTest {
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )
        controller.setMode(ExecutionMode.DRY_RUN)

        val job = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        job.join()

        assertEquals(0, driver.executedActions.size)
        assertEquals(1, driver.dryRunPreviews.size)
        assertTrue(driver.dryRunPreviews.single().second.contains("DRY RUN"))
    }

    @Test
    fun guideModeShowsHighlightAndNeverClicks() = runTest {
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )
        controller.setMode(ExecutionMode.GUIDE)

        val job = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        job.join()

        assertEquals(0, driver.executedActions.size)
        assertEquals(1, driver.guideHighlights.size)
        assertTrue(controller.snapshot.value.state is AgentState.Guiding)

        // Mutating non-tap action (scroll) is blocked in Guide Mode with zero clicks.
        val scrollJob = controller.submitUserCommand("scroll down")
        advanceUntilIdle()
        scrollJob.join()
        assertEquals(0, driver.executedActions.size)
    }

    @Test
    fun irreversibleActionRequiresConfirmThenApprovesOrCancels() = runTest {
        val payNode = UiNode(
            id = 9,
            text = "Pay $25",
            bounds = UiRect(100, 1200, 900, 1360),
            clickable = true,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = defaultSnapshot(extraNodes = listOf(payNode)))
        val cloud = FakeCloudPlanner { _, _, _ ->
            CloudPlanResult(
                action = UiAction.Tap(500, 1280, nodeId = 9, label = "Pay $25"),
                spokenReply = "Ready to pay $25",
                modelId = "gpt-6-luna",
                transportMs = 50L,
                inferenceMs = 300L,
                estimatedCostUsd = 0.0012,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        // 1. Escalates to cloud, pauses at AwaitingConfirm without clicking.
        val job1 = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        job1.join()

        assertEquals(1, cloud.callCount)
        assertEquals(0, driver.executedActions.size)
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        // 2. Cancel returns to Listening with zero clicks.
        controller.cancelPendingConfirm()
        assertEquals(0, driver.executedActions.size)
        assertTrue(controller.snapshot.value.state is AgentState.Listening)

        // 3. Re-submit and approve -> executes exact approved Tap and records metrics.
        val job2 = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        job2.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        val approveJob = controller.approvePendingConfirm()
        advanceUntilIdle()
        approveJob.join()

        assertEquals(1, driver.executedActions.size)
        assertEquals("Pay $25", (driver.executedActions.single() as UiAction.Tap).label)
        assertTrue(controller.snapshot.value.state is AgentState.Listening)
        assertEquals(300L, controller.snapshot.value.lastMetrics?.t2InferenceMs)
    }

    @Test
    fun hardStopCancelsInFlightCloudPlanAndAbortsGestures() = runTest {
        val gate = CompletableDeferred<Unit>()
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner { _, _, _ ->
            gate.await()
            CloudPlanResult(
                action = UiAction.Tap(250, 260, nodeId = 1, label = "Settings"),
                spokenReply = "Tapping",
                modelId = "gpt-6-luna",
                transportMs = 20L,
                inferenceMs = 100L,
                estimatedCostUsd = 0.001,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val inFlight = controller.submitUserCommand("find the cheapest flight")
        testScheduler.runCurrent()

        controller.hardStop("User touched screen")
        gate.complete(Unit)
        advanceUntilIdle()
        inFlight.join()

        assertEquals(0, driver.executedActions.size)
        assertEquals(1, driver.abortCount)
        assertTrue(driver.clearOverlayCount >= 1)
        val state = controller.snapshot.value.state
        assertTrue(state is AgentState.UserOverride)
        assertEquals("User touched screen", (state as AgentState.UserOverride).reason)
    }

    @Test
    fun secureScreenPausesBeforeCallingCloud() = runTest {
        val secureSnap = defaultSnapshot().copy(isSecureScreen = true, packageName = "com.vaultbank.app")
        val driver = FakeDeviceDriver(snapshotToReturn = secureSnap)
        val cloud = FakeCloudPlanner()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        job.join()

        assertEquals(0, cloud.callCount)
        assertEquals(0, driver.executedActions.size)
        assertTrue(controller.snapshot.value.state is AgentState.SecurePaused)
    }

    @Test
    fun wakeListeningUpdatesLiveCaption() = runTest {
        val controller = AgentSessionController(
            driver = FakeDeviceDriver(),
            cloudPlanner = FakeCloudPlanner(),
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        controller.wakeListening("open maps")
        assertEquals(AgentState.Listening("open maps"), controller.snapshot.value.state)

        controller.wakeListening()
        assertEquals(AgentState.Listening("Listening..."), controller.snapshot.value.state)
    }

    @Test
    fun submitUserCommandClearsOverlaysAtStartOfNewCommand() = runTest {
        val driver = FakeDeviceDriver()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = FakeCloudPlanner(),
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )
        controller.setMode(ExecutionMode.GUIDE)

        assertEquals(0, driver.clearOverlayCount)

        val firstJob = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        firstJob.join()
        assertEquals(1, driver.clearOverlayCount)

        val secondJob = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        secondJob.join()
        assertEquals(2, driver.clearOverlayCount)
    }

    @Test
    fun captureSnapshotExceptionRecoversCleanlyToListening() = runTest {
        val driver = FakeDeviceDriver().apply {
            captureSnapshotException = IllegalStateException("Binder IPC timeout")
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = FakeCloudPlanner(),
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        job.join()

        val state = controller.snapshot.value.state
        assertTrue(state is AgentState.Listening)
        assertEquals("Recovered from error: Binder IPC timeout", (state as AgentState.Listening).caption)
        assertEquals(1, controller.snapshot.value.steps.size)
        assertEquals(false, controller.snapshot.value.steps.single().succeeded)
    }

    @Test
    fun executeActionExceptionRecoversCleanlyToListening() = runTest {
        val driver = FakeDeviceDriver().apply {
            executeActionException = IllegalStateException("Accessibility gesture failed")
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = FakeCloudPlanner(),
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        job.join()

        val state = controller.snapshot.value.state
        assertTrue(state is AgentState.Listening)
        assertEquals("Recovered from error: Accessibility gesture failed", (state as AgentState.Listening).caption)
    }

    @Test
    fun rapidBackToBackCommandsCancelPriorInFlightJob() = runTest {
        val gate = CompletableDeferred<Unit>()
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner { _, _, _ ->
            gate.await()
            CloudPlanResult(
                action = UiAction.SpeakOnly("Stale cloud reply"),
                spokenReply = "Stale cloud reply",
                modelId = "gpt-6-luna",
                transportMs = 10L,
                inferenceMs = 50L,
                estimatedCostUsd = 0.001,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val firstJob = controller.submitUserCommand("find the cheapest flight")
        testScheduler.runCurrent()

        val secondJob = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        secondJob.join()

        assertTrue(firstJob.isCancelled)
        assertEquals(1, driver.executedActions.size)
        assertTrue(driver.executedActions.single() is UiAction.Tap)
    }

    companion object {
        private fun defaultSnapshot(extraNodes: List<UiNode> = emptyList()): ScreenSnapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(
                    id = 1,
                    text = "Settings",
                    bounds = UiRect(100, 200, 400, 320),
                    clickable = true,
                ),
            ) + extraNodes,
            meanLuma = 120.0,
        )
    }
}
