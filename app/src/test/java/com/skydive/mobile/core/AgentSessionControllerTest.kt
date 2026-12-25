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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AgentSessionControllerTest {

    private data class PlanCall(
        val userCommand: String,
        val snapshot: ScreenSnapshot,
        val mode: ExecutionMode,
        val history: List<String>,
        val stepIndex: Int,
        val maxSteps: Int,
        val reflectionHint: String?,
    )

    private class FakeDeviceDriver(
        var snapshotToReturn: ScreenSnapshot = defaultSnapshot(),
        var onExecuteAction: ((UiAction) -> Unit)? = null,
    ) : DeviceDriver {
        val executedActions = mutableListOf<UiAction>()
        val executedWithFlags = mutableListOf<Triple<UiAction, Boolean, Boolean>>()
        val settledActions = mutableListOf<UiAction>()
        val guideHighlights = mutableListOf<Triple<UiRect, String, String>>()
        val dryRunPreviews = mutableListOf<Pair<UiRect, String>>()
        val spokenMessages = mutableListOf<String>()
        var abortCount = 0
        var clearOverlayCount = 0
        var captureSnapshotException: Throwable? = null
        var executeActionException: Throwable? = null
        var waitForUiSettleBlock: (suspend (UiAction) -> Unit)? = null

        override suspend fun captureSnapshot(includeScreenshot: Boolean): ScreenSnapshot {
            captureSnapshotException?.let { throw it }
            return snapshotToReturn
        }

        override suspend fun executeAction(
            action: UiAction,
            userConfirmed: Boolean,
            biometricVerified: Boolean,
        ): ActionResult {
            executeActionException?.let { throw it }
            executedActions += action
            executedWithFlags += Triple(action, userConfirmed, biometricVerified)
            onExecuteAction?.invoke(action)
            return ActionResult(succeeded = true, message = "Executed ${action.intentReason}", dispatchMs = 18L)
        }

        override suspend fun waitForUiSettle(action: UiAction) {
            settledActions += action
            waitForUiSettleBlock?.invoke(action)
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
        var planBlock: suspend (PlanCall) -> CloudPlanResult = { _ ->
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
        val recordedCalls = mutableListOf<PlanCall>()

        override suspend fun planNextAction(
            userCommand: String,
            snapshot: ScreenSnapshot,
            mode: ExecutionMode,
            history: List<String>,
            stepIndex: Int,
            maxSteps: Int,
            reflectionHint: String?,
        ): CloudPlanResult {
            callCount++
            val call = PlanCall(
                userCommand = userCommand,
                snapshot = snapshot,
                mode = mode,
                history = history,
                stepIndex = stepIndex,
                maxSteps = maxSteps,
                reflectionHint = reflectionHint,
            )
            recordedCalls += call
            return planBlock(call)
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
    fun setActiveSttLabelUpdatesSessionSnapshot() = runTest {
        val controller = AgentSessionController(
            driver = FakeDeviceDriver(),
            cloudPlanner = FakeCloudPlanner(),
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        controller.setActiveSttLabel("Groq Whisper")
        assertEquals("Groq Whisper", controller.snapshot.value.activeSttLabel)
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
        val paidReceiptSnapshot = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(
                    id = 20,
                    text = "Sent $25 to Alex",
                    bounds = UiRect(100, 400, 900, 540),
                    clickable = false,
                ),
            ),
            meanLuma = 120.0,
        )
        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = defaultSnapshot(extraNodes = listOf(payNode)),
            onExecuteAction = { action ->
                if (action is UiAction.Tap && action.nodeId == 9) {
                    driver.snapshotToReturn = paidReceiptSnapshot
                }
            },
        )
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.Tap(500, 1280, nodeId = 9, label = "Pay $25"),
                    spokenReply = "Ready to pay $25",
                    modelId = "gpt-6-luna",
                    transportMs = 50L,
                    inferenceMs = 300L,
                    estimatedCostUsd = 0.0012,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Sent $25 to Alex."),
                    spokenReply = "Sent $25 to Alex.",
                    modelId = "gpt-6-luna",
                    transportMs = 40L,
                    inferenceMs = 300L,
                    estimatedCostUsd = 0.001,
                )
            }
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

        // 3. Re-submit and approve -> executes exact approved Tap, settles, resumes loop to FinishTask!
        val job2 = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        job2.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        val approveJob = controller.approvePendingConfirm()
        advanceUntilIdle()
        approveJob.join()

        assertEquals(1, driver.executedActions.size)
        assertEquals(1, driver.settledActions.size)
        assertEquals("Pay $25", (driver.executedActions.single() as UiAction.Tap).label)
        assertEquals(AgentState.Listening("Sent $25 to Alex."), controller.snapshot.value.state)
        assertNull(controller.snapshot.value.activeGoal)
        assertEquals(300L, controller.snapshot.value.lastMetrics?.t2InferenceMs)
        assertTrue(controller.snapshot.value.steps.any { it.routeBadge.contains("CONFIRMED") })
    }

    @Test
    fun multiStepThreeActionChainCompletesAutonomouslyWithWaitForUiSettle() = runTest {
        val homeSnap = defaultSnapshot()
        val youtubeSnap = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.google.android.youtube",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(
                    id = 5,
                    text = "Lo-Fi Beats Radio",
                    bounds = UiRect(80, 400, 1000, 620),
                    clickable = true,
                ),
            ),
            meanLuma = 120.0,
        )
        val playingSnap = ScreenSnapshot(
            generation = 3L,
            timestampMs = 3000L,
            packageName = "com.google.android.youtube",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(
                    id = 6,
                    text = "Pause video",
                    bounds = UiRect(400, 300, 680, 500),
                    clickable = true,
                ),
            ),
            meanLuma = 120.0,
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = homeSnap,
            onExecuteAction = { action ->
                when (action) {
                    is UiAction.OpenApp -> driver.snapshotToReturn = youtubeSnap
                    is UiAction.Tap -> driver.snapshotToReturn = playingSnap
                    else -> Unit
                }
            },
        )

        val cloud = FakeCloudPlanner { call ->
            when (call.stepIndex) {
                1 -> CloudPlanResult(
                    action = UiAction.OpenApp(
                        appName = "YouTube",
                        deepLinkUri = "https://www.youtube.com/results?search_query=lo-fi+beats",
                        intentReason = "Open YouTube search for lo-fi beats",
                    ),
                    spokenReply = "Opening YouTube",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 30L,
                    inferenceMs = 180L,
                    estimatedCostUsd = 0.0005,
                )
                2 -> CloudPlanResult(
                    action = UiAction.Tap(
                        x = 540,
                        y = 510,
                        nodeId = 5,
                        label = "Lo-Fi Beats Radio",
                        intentReason = "Tap Lo-Fi Beats Radio",
                    ),
                    spokenReply = "Playing Lo-Fi Beats Radio",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 30L,
                    inferenceMs = 190L,
                    estimatedCostUsd = 0.0005,
                )
                else -> CloudPlanResult(
                    action = UiAction.FinishTask("Playing Lo-Fi Beats Radio on YouTube."),
                    spokenReply = "Playing Lo-Fi Beats Radio on YouTube.",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 25L,
                    inferenceMs = 150L,
                    estimatedCostUsd = 0.0004,
                )
            }
        }

        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("Open YouTube and play lo-fi beats")
        advanceUntilIdle()
        job.join()

        assertEquals(3, cloud.callCount)
        assertEquals(listOf(1, 2, 3), cloud.recordedCalls.map { it.stepIndex })
        assertEquals(10, cloud.recordedCalls.first().maxSteps)
        assertTrue(cloud.recordedCalls[1].history.size == 1)
        assertTrue(cloud.recordedCalls[2].history.size == 2)

        assertEquals(2, driver.executedActions.size)
        assertTrue(driver.executedActions[0] is UiAction.OpenApp)
        assertTrue(driver.executedActions[1] is UiAction.Tap)
        assertEquals(2, driver.settledActions.size)

        assertEquals(
            AgentState.Listening("Playing Lo-Fi Beats Radio on YouTube."),
            controller.snapshot.value.state,
        )
        assertNull(controller.snapshot.value.activeGoal)
        assertEquals(0, controller.snapshot.value.currentStepIndex)
        assertEquals(listOf("Playing Lo-Fi Beats Radio on YouTube."), driver.spokenMessages)
    }

    @Test
    fun compoundCommandBypassesLocalRouterAndRunsMultiStepCloudLoop() = runTest {
        val darkThemeNode = UiNode(
            id = 2,
            text = "Dark Theme",
            bounds = UiRect(100, 400, 900, 520),
            checkable = true,
            checked = true,
        )
        val openMapsNode = UiNode(
            id = 3,
            text = "Open Maps",
            bounds = UiRect(100, 600, 900, 720),
            clickable = true,
        )
        val initialSnap = defaultSnapshot(extraNodes = listOf(darkThemeNode, openMapsNode))
        val toggledSnap = defaultSnapshot(
            extraNodes = listOf(darkThemeNode.copy(checked = false), openMapsNode),
        )
        val mapsSnap = ScreenSnapshot(
            generation = 3L,
            timestampMs = 3000L,
            packageName = "com.google.android.apps.maps",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(UiNode(id = 10, text = "Search here", bounds = UiRect(100, 100, 900, 220), clickable = true)),
            meanLuma = 120.0,
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = initialSnap,
            onExecuteAction = { action ->
                if (action is UiAction.Tap && action.nodeId == 2) {
                    driver.snapshotToReturn = toggledSnap
                } else if (action is UiAction.Tap && action.nodeId == 3) {
                    driver.snapshotToReturn = mapsSnap
                }
            },
        )
        val cloud = FakeCloudPlanner { call ->
            when (call.stepIndex) {
                1 -> CloudPlanResult(
                    action = UiAction.Tap(500, 460, nodeId = 2, label = "Dark Theme", intentReason = "Turn off Dark Theme"),
                    spokenReply = "Turning off Dark Theme",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 20L,
                    inferenceMs = 150L,
                    estimatedCostUsd = 0.0005,
                )
                2 -> CloudPlanResult(
                    action = UiAction.Tap(500, 660, nodeId = 3, label = "Open Maps", intentReason = "Tap Open Maps"),
                    spokenReply = "Opening Maps",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 20L,
                    inferenceMs = 150L,
                    estimatedCostUsd = 0.0005,
                )
                else -> CloudPlanResult(
                    action = UiAction.FinishTask("Turned off Dark Theme and opened Maps."),
                    spokenReply = "Turned off Dark Theme and opened Maps.",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 20L,
                    inferenceMs = 120L,
                    estimatedCostUsd = 0.0004,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("Turn off Dark Theme and tap Open Maps")
        advanceUntilIdle()
        job.join()

        assertEquals(3, cloud.callCount)
        assertEquals(2, driver.executedActions.size)
        assertEquals(2, (driver.executedActions[0] as UiAction.Tap).nodeId)
        assertEquals(3, (driver.executedActions[1] as UiAction.Tap).nodeId)
        assertEquals(
            AgentState.Listening("Turned off Dark Theme and opened Maps."),
            controller.snapshot.value.state,
        )
    }

    @Test
    fun noOpDetectionInjectsReflectionHintOnStrikeOneAndTerminatesOnStrikeThree() = runTest {
        // Screen NEVER changes after actions -> consecutive no-op strikes 1, 2, 3!
        val driver = FakeDeviceDriver(snapshotToReturn = defaultSnapshot())
        val cloud = FakeCloudPlanner { call ->
            CloudPlanResult(
                action = UiAction.Tap(
                    x = 250 + call.stepIndex * 10,
                    y = 260,
                    nodeId = 1,
                    label = "Settings",
                    intentReason = "Tap Settings attempt ${call.stepIndex}",
                ),
                spokenReply = "Tapping Settings",
                modelId = "deepseek-v4.1-flash-fast",
                transportMs = 20L,
                inferenceMs = 120L,
                estimatedCostUsd = 0.0004,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("open settings and find battery")
        advanceUntilIdle()
        job.join()

        // Exactly 3 strikes before graceful stuck-loop exit.
        assertEquals(3, cloud.callCount)
        assertEquals(3, driver.executedActions.size)
        assertNull(cloud.recordedCalls[0].reflectionHint)
        assertNotNull(cloud.recordedCalls[1].reflectionHint)
        assertTrue(cloud.recordedCalls[1].reflectionHint!!.contains("no visible UI change"))
        assertNotNull(cloud.recordedCalls[2].reflectionHint)

        val expectedMsg = "I couldn't make further progress on that screen."
        assertEquals(AgentState.Listening(expectedMsg), controller.snapshot.value.state)
        assertNull(controller.snapshot.value.activeGoal)
        assertTrue(driver.spokenMessages.contains(expectedMsg))
    }

    @Test
    fun confirmationGatePausesMidLoopAndApproveResumesToFinishTask() = runTest {
        val openWalletSnap = defaultSnapshot(
            extraNodes = listOf(
                UiNode(id = 4, text = "QuickPay", bounds = UiRect(100, 500, 400, 620), clickable = true),
            ),
        )
        val payScreenSnap = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.example.quickpay",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 9, text = "Send $25", bounds = UiRect(100, 1200, 900, 1360), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val receiptSnap = ScreenSnapshot(
            generation = 3L,
            timestampMs = 3000L,
            packageName = "com.example.quickpay",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 12, text = "Payment Sent", bounds = UiRect(100, 400, 900, 540), clickable = false),
            ),
            meanLuma = 120.0,
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = openWalletSnap,
            onExecuteAction = { action ->
                when {
                    action is UiAction.Tap && action.nodeId == 4 -> driver.snapshotToReturn = payScreenSnap
                    action is UiAction.Tap && action.nodeId == 9 -> driver.snapshotToReturn = receiptSnap
                }
            },
        )
        val cloud = FakeCloudPlanner { call ->
            when (call.stepIndex) {
                1 -> CloudPlanResult(
                    action = UiAction.Tap(250, 560, nodeId = 4, label = "QuickPay", intentReason = "Open QuickPay"),
                    spokenReply = "Opening QuickPay",
                    modelId = "gpt-6-luna",
                    transportMs = 25L,
                    inferenceMs = 150L,
                    estimatedCostUsd = 0.0006,
                )
                2 -> CloudPlanResult(
                    action = UiAction.Tap(500, 1280, nodeId = 9, label = "Send $25", intentReason = "Tap Send $25"),
                    spokenReply = "Sending $25",
                    modelId = "gpt-6-luna",
                    transportMs = 25L,
                    inferenceMs = 150L,
                    estimatedCostUsd = 0.0006,
                )
                else -> CloudPlanResult(
                    action = UiAction.FinishTask("Payment of $25 completed."),
                    spokenReply = "Payment of $25 completed.",
                    modelId = "gpt-6-luna",
                    transportMs = 25L,
                    inferenceMs = 120L,
                    estimatedCostUsd = 0.0005,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        // Step 1 executes QuickPay tap, Step 2 pauses at AwaitingConfirm for Send $25!
        val job = controller.submitUserCommand("open QuickPay and send $25 to Alex")
        advanceUntilIdle()
        job.join()

        assertEquals(2, cloud.callCount)
        assertEquals(1, driver.executedActions.size)
        assertEquals(4, (driver.executedActions[0] as UiAction.Tap).nodeId)
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)
        assertEquals("open QuickPay and send $25 to Alex", controller.snapshot.value.activeGoal)
        assertEquals(2, controller.snapshot.value.currentStepIndex)

        // Approving executes Step 2, waits for settle, and autonomously continues to Step 3 (FinishTask)!
        val approveJob = controller.approvePendingConfirm()
        advanceUntilIdle()
        approveJob.join()

        assertEquals(3, cloud.callCount)
        assertEquals(3, cloud.recordedCalls.last().stepIndex)
        assertEquals(2, driver.executedActions.size)
        assertEquals(9, (driver.executedActions[1] as UiAction.Tap).nodeId)
        assertEquals(2, driver.settledActions.size)
        assertEquals(AgentState.Listening("Payment of $25 completed."), controller.snapshot.value.state)
        assertNull(controller.snapshot.value.activeGoal)
    }

    @Test
    fun hardStopCancelsMidMultiStepLoopCleanly() = runTest {
        val step2Gate = CompletableDeferred<Unit>()
        val step2Snap = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.example.other",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(UiNode(id = 8, text = "Next", bounds = UiRect(100, 100, 300, 200), clickable = true)),
            meanLuma = 120.0,
        )
        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = defaultSnapshot(),
            onExecuteAction = { driver.snapshotToReturn = step2Snap },
        )
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.OpenApp("YouTube", intentReason = "Open YouTube"),
                    spokenReply = "Opening YouTube",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 20L,
                    inferenceMs = 100L,
                    estimatedCostUsd = 0.0004,
                )
            } else {
                step2Gate.await()
                CloudPlanResult(
                    action = UiAction.Tap(200, 150, nodeId = 8, label = "Next"),
                    spokenReply = "Tapping Next",
                    modelId = "deepseek-v4.1-flash-fast",
                    transportMs = 20L,
                    inferenceMs = 100L,
                    estimatedCostUsd = 0.0004,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("open youtube and tap next")
        testScheduler.runCurrent()

        // Step 1 ran and settled; loop is now suspended waiting on Step 2 cloud call.
        assertEquals(1, driver.executedActions.size)
        assertEquals(2, cloud.callCount)

        controller.hardStop("User tapped orb")
        step2Gate.complete(Unit)
        advanceUntilIdle()
        job.join()

        // Step 2 must NEVER execute after hardStop.
        assertEquals(1, driver.executedActions.size)
        assertEquals(1, driver.abortCount)
        assertEquals(AgentState.UserOverride("User tapped orb"), controller.snapshot.value.state)
        assertNull(controller.snapshot.value.activeGoal)
        assertEquals(0, controller.snapshot.value.currentStepIndex)
    }

    @Test
    fun hardStopCancelsInFlightCloudPlanAndAbortsGestures() = runTest {
        val gate = CompletableDeferred<Unit>()
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner { _ ->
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
        assertEquals(AgentState.Listening("open maps", isMicActive = true), controller.snapshot.value.state)

        controller.updateListeningCaption("open maps coffee")
        assertEquals(AgentState.Listening("open maps coffee", isMicActive = true), controller.snapshot.value.state)

        controller.wakeListening()
        assertEquals(AgentState.Listening("Listening...", isMicActive = true), controller.snapshot.value.state)
    }

    @Test
    fun stopWithTrailingPunctuationTriggersImmediateHardStop() = runTest {
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val stopJob = controller.submitUserCommand("Stop.")
        advanceUntilIdle()
        stopJob.join()

        assertTrue(controller.snapshot.value.state is AgentState.UserOverride)
        assertEquals(1, driver.abortCount)
        assertEquals(0, cloud.callCount)

        val cancelJob = controller.submitUserCommand("Cancel!")
        advanceUntilIdle()
        cancelJob.join()

        assertTrue(controller.snapshot.value.state is AgentState.UserOverride)
        assertEquals(2, driver.abortCount)
    }

    @Test
    fun postCommandListeningHasMicInactiveAndStartListeningSessionCancelsActiveLoop() = runTest {
        val gate = CompletableDeferred<Unit>()
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner { _ ->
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

        // Post-command Listening must have isMicActive == false.
        val localJob = controller.submitUserCommand("tap settings")
        advanceUntilIdle()
        localJob.join()
        val postState = controller.snapshot.value.state as AgentState.Listening
        assertFalse(postState.isMicActive)

        // updateListeningCaption must NOT overwrite a post-command inactive Listening state.
        controller.updateListeningCaption("stale partial")
        assertEquals(postState.caption, (controller.snapshot.value.state as AgentState.Listening).caption)

        // Start a multi-step cloud loop, then startListeningSession -> cancels loop and activates mic.
        val multiStepJob = controller.submitUserCommand("open youtube and play lo-fi")
        testScheduler.runCurrent()

        controller.startListeningSession("Listening now...")
        gate.complete(Unit)
        advanceUntilIdle()
        multiStepJob.join()

        val activeListening = controller.snapshot.value.state as AgentState.Listening
        assertTrue(activeListening.isMicActive)
        assertEquals("Listening now...", activeListening.caption)
        assertNull(controller.snapshot.value.activeGoal)
        assertEquals(1, driver.abortCount)
        assertEquals(1, driver.executedActions.size) // Only the initial local tap executed.
    }

    @Test
    fun selfClickOnOwnAppRecoversViaReflectionHintInMultiStepLoop() = runTest {
        val aeroSnap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.skydive.mobile",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Settings", bounds = UiRect(100, 200, 400, 320), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val androidSettingsSnap = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.android.settings",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 2, text = "Battery", bounds = UiRect(100, 400, 900, 520), clickable = true),
            ),
            meanLuma = 120.0,
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = aeroSnap,
            onExecuteAction = { action ->
                if (action is UiAction.OpenApp && action.appName.equals("Settings", ignoreCase = true)) {
                    driver.snapshotToReturn = androidSettingsSnap
                }
            },
        )
        val cloud = FakeCloudPlanner { call ->
            when (call.stepIndex) {
                1 -> CloudPlanResult(
                    action = UiAction.Tap(250, 260, nodeId = 1, label = "Settings", intentReason = "Tap Settings"),
                    spokenReply = "Tapping Settings",
                    modelId = "gpt-6-luna",
                    transportMs = 20L,
                    inferenceMs = 100L,
                    estimatedCostUsd = 0.0005,
                )
                2 -> CloudPlanResult(
                    action = UiAction.OpenApp("Settings", deepLinkUri = "android.settings.SETTINGS", intentReason = "Open Settings"),
                    spokenReply = "Opening Settings",
                    modelId = "gpt-6-luna",
                    transportMs = 20L,
                    inferenceMs = 100L,
                    estimatedCostUsd = 0.0005,
                )
                else -> CloudPlanResult(
                    action = UiAction.FinishTask("Opened Android Settings."),
                    spokenReply = "Opened Android Settings.",
                    modelId = "gpt-6-luna",
                    transportMs = 20L,
                    inferenceMs = 100L,
                    estimatedCostUsd = 0.0004,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("open android settings and check battery")
        advanceUntilIdle()
        job.join()

        assertEquals(3, cloud.callCount)
        assertNull(cloud.recordedCalls[0].reflectionHint)
        assertNotNull(cloud.recordedCalls[1].reflectionHint)
        assertTrue(cloud.recordedCalls[1].reflectionHint!!.contains("Blocked self-click on AERO app (com.skydive.mobile)"))
        assertEquals(1, driver.executedActions.size)
        assertTrue(driver.executedActions.single() is UiAction.OpenApp)
        assertEquals(AgentState.Listening("Opened Android Settings.", isMicActive = false), controller.snapshot.value.state)
    }

    @Test
    fun modeOverrideDryRunDoesNotMutatePersistentActMode() = runTest {
        val driver = FakeDeviceDriver()
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = FakeCloudPlanner(),
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )
        assertEquals(ExecutionMode.ACT, controller.snapshot.value.mode)

        val job = controller.submitUserCommand("tap settings", modeOverride = ExecutionMode.DRY_RUN)
        advanceUntilIdle()
        job.join()

        assertEquals(ExecutionMode.ACT, controller.snapshot.value.mode)
        assertEquals(0, driver.executedActions.size)
        assertEquals(1, driver.dryRunPreviews.size)
        val finalState = controller.snapshot.value.state as AgentState.Listening
        assertFalse(finalState.isMicActive)
    }

    @Test
    fun isOwnPackageAllowedEvaluatedDynamicallyPerStep() = runTest {
        var testLabOpen = false
        val aeroSnap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.skydive.mobile",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Test Button", bounds = UiRect(100, 200, 400, 320), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val afterTapSnap = aeroSnap.copy(
            generation = 2L,
            nodes = listOf(
                UiNode(id = 1, text = "Test Button Clicked", bounds = UiRect(100, 200, 400, 320), clickable = true),
            ),
        )
        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = aeroSnap,
            onExecuteAction = { driver.snapshotToReturn = afterTapSnap },
        )
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.Tap(250, 260, nodeId = 1, label = "Test Button", intentReason = "Tap Test Button"),
                    spokenReply = "Tapping Test Button",
                    modelId = "gpt-6-luna",
                    transportMs = 10L,
                    inferenceMs = 50L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Done in Test Lab."),
                    spokenReply = "Done in Test Lab.",
                    modelId = "gpt-6-luna",
                    transportMs = 10L,
                    inferenceMs = 50L,
                    estimatedCostUsd = 0.0002,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
            isOwnPackageAllowed = { testLabOpen },
        )

        testLabOpen = true
        val job = controller.submitUserCommand("tap test button and verify")
        advanceUntilIdle()
        job.join()

        assertEquals(1, driver.executedActions.size)
        assertEquals(AgentState.Listening("Done in Test Lab.", isMicActive = false), controller.snapshot.value.state)
    }

    @Test
    fun approvePendingConfirmGuardsDoubleApprovalAndExcludesPausedTimeFromWallBudget() = runTest {
        var fakeNowMs = 1_000L
        val payNode = UiNode(
            id = 9,
            text = "Pay $25",
            bounds = UiRect(100, 1200, 900, 1360),
            clickable = true,
        )
        val receiptSnap = defaultSnapshot(
            extraNodes = listOf(UiNode(id = 20, text = "Paid", bounds = UiRect(100, 400, 900, 540), clickable = false)),
        )
        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = defaultSnapshot(extraNodes = listOf(payNode)),
            onExecuteAction = { driver.snapshotToReturn = receiptSnap },
        )
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.Tap(500, 1280, nodeId = 9, label = "Pay $25"),
                    spokenReply = "Paying $25",
                    modelId = "gpt-6-luna",
                    transportMs = 20L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0005,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Payment complete."),
                    spokenReply = "Payment complete.",
                    modelId = "gpt-6-luna",
                    transportMs = 20L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0005,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
            clockMs = { fakeNowMs },
        )

        val job = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        job.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        // Simulate user taking 90 seconds (> 60s wall-clock budget) to read the confirmation card.
        fakeNowMs += 90_000L

        // Double-tap approve rapidly: must execute exactly once and resume without hitting timeout!
        val approve1 = controller.approvePendingConfirm()
        val approve2 = controller.approvePendingConfirm()
        advanceUntilIdle()
        approve1.join()
        approve2.join()

        assertEquals(1, driver.executedActions.size)
        assertEquals(2, cloud.callCount)
        assertEquals(AgentState.Listening("Payment complete.", isMicActive = false), controller.snapshot.value.state)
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
        val cloud = FakeCloudPlanner { _ ->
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

    @Test
    fun confirmedDeepLinkPassesUserConfirmedAndBiometricVerifiedOnlyOnApproval() = runTest {
        val driver = FakeDeviceDriver()
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.OpenApp(
                        appName = "UPI",
                        deepLinkUri = "upi://pay?pa=alice@upi&am=100",
                        intentReason = "Open UPI payment",
                    ),
                    spokenReply = "Opening UPI",
                    modelId = "gpt-6-luna",
                    transportMs = 20L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.001,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Done"),
                    spokenReply = "Done",
                    modelId = "gpt-6-luna",
                    transportMs = 10L,
                    inferenceMs = 50L,
                    estimatedCostUsd = 0.001,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        // 1. Unconfirmed benign OpenApp passes userConfirmed=false, biometricVerified=false.
        val openMapsJob = controller.submitUserCommand("open maps")
        advanceUntilIdle()
        openMapsJob.join()
        assertEquals(1, driver.executedWithFlags.size)
        assertFalse(driver.executedWithFlags[0].second)
        assertFalse(driver.executedWithFlags[0].third)

        // 2. Payment deep link pauses in AwaitingConfirm and ONLY passes (true, true) after approval.
        val payJob = controller.submitUserCommand("pay alice 100 rupees on upi")
        advanceUntilIdle()
        payJob.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)
        assertEquals(1, driver.executedWithFlags.size)

        val approveJob = controller.approvePendingConfirm()
        advanceUntilIdle()
        approveJob.join()
        assertEquals(2, driver.executedWithFlags.size)
        val (approvedAction, confirmed, biometric) = driver.executedWithFlags[1]
        assertTrue(approvedAction is UiAction.OpenApp)
        assertEquals("upi://pay?pa=alice@upi&am=100", (approvedAction as UiAction.OpenApp).deepLinkUri)
        assertTrue("Expected userConfirmed=true after approvePendingConfirm()", confirmed)
        assertTrue("Expected biometricVerified=true when ConfirmRequest.requiresBiometric=true", biometric)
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
