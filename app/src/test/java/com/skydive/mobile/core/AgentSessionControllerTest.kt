package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.ActionResult
import com.skydive.mobile.core.model.AgentState
import com.skydive.mobile.core.model.CloudPlanBatch
import com.skydive.mobile.core.model.CloudPlanContext
import com.skydive.mobile.core.model.CloudPlanResult
import com.skydive.mobile.core.model.CloudPlanner
import com.skydive.mobile.core.model.DeviceDriver
import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.OpenCodeGoModels
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.router.SafetyDecision
import com.skydive.mobile.core.router.SafetyGate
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
        val context: CloudPlanContext = CloudPlanContext(),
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
        val captureIncludeScreenshotFlags = mutableListOf<Boolean>()
        val onDemandVisualCalls = mutableListOf<Pair<ScreenSnapshot?, List<UiRect>>>()
        var visualBytesToReturn: ByteArray? = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0xFF.toByte(), 0xD9.toByte())
        var topAppNames: List<String> = listOf("Maps", "YouTube", "Gmail")
        var abortCount = 0
        var clearOverlayCount = 0
        var captureSnapshotException: Throwable? = null
        var executeActionException: Throwable? = null
        var executeActionResultOverride: ((UiAction) -> ActionResult?)? = null
        var waitForUiSettleBlock: (suspend (UiAction) -> Unit)? = null

        override suspend fun captureSnapshot(includeScreenshot: Boolean): ScreenSnapshot {
            captureSnapshotException?.let { throw it }
            captureIncludeScreenshotFlags += includeScreenshot
            return snapshotToReturn
        }

        override suspend fun captureOnDemandVisual(
            snapshot: ScreenSnapshot?,
            redactionRects: List<UiRect>,
        ): ByteArray? {
            onDemandVisualCalls += snapshot to redactionRects
            return visualBytesToReturn
        }

        override fun listTopAppNames(limit: Int): List<String> = topAppNames.take(limit)

        override suspend fun executeAction(
            action: UiAction,
            userConfirmed: Boolean,
            biometricVerified: Boolean,
        ): ActionResult {
            executeActionException?.let { throw it }
            executedActions += action
            executedWithFlags += Triple(action, userConfirmed, biometricVerified)
            onExecuteAction?.invoke(action)
            executeActionResultOverride?.invoke(action)?.let { return it }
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
        var batchBlock: (suspend (PlanCall) -> CloudPlanBatch)? = null
        var callCount = 0
        var cancelRequestCount = 0
        val recordedCalls = mutableListOf<PlanCall>()

        override fun cancelActiveRequest() {
            cancelRequestCount++
        }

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

        override suspend fun planNextActions(
            userCommand: String,
            snapshot: ScreenSnapshot,
            mode: ExecutionMode,
            history: List<String>,
            stepIndex: Int,
            maxSteps: Int,
            reflectionHint: String?,
            context: CloudPlanContext,
        ): CloudPlanBatch {
            val customBatch = batchBlock
            if (customBatch != null) {
                callCount++
                val call = PlanCall(
                    userCommand = userCommand,
                    snapshot = snapshot,
                    mode = mode,
                    history = history,
                    stepIndex = stepIndex,
                    maxSteps = maxSteps,
                    reflectionHint = reflectionHint,
                    context = context,
                )
                recordedCalls += call
                return customBatch(call)
            }
            callCount++
            val call = PlanCall(
                userCommand = userCommand,
                snapshot = snapshot,
                mode = mode,
                history = history,
                stepIndex = stepIndex,
                maxSteps = maxSteps,
                reflectionHint = reflectionHint,
                context = context,
            )
            recordedCalls += call
            val single = planBlock(call)
            return CloudPlanBatch(
                actions = listOf(single.action),
                spokenReply = single.spokenReply,
                modelId = single.modelId,
                transportMs = single.transportMs,
                inferenceMs = single.inferenceMs,
                estimatedCostUsd = single.estimatedCostUsd,
                rawError = single.rawError,
            )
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
        assertEquals(AgentSessionController.MAX_AUTONOMOUS_STEPS, cloud.recordedCalls.first().maxSteps)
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

    @Test
    fun treeFirstSkipsVisionOnLabeledScreenAndTriggersOnBlindSpots() = runTest {
        val labeledScreen = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.shop",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Search", bounds = UiRect(40, 120, 900, 220), clickable = true),
                UiNode(id = 2, text = "Cart", bounds = UiRect(920, 120, 1040, 220), clickable = true),
                UiNode(id = 3, text = "Deals", bounds = UiRect(40, 300, 500, 420), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val blindCanvasScreen = ScreenSnapshot(
            generation = 2L,
            timestampMs = 2000L,
            packageName = "com.example.fluttergame",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "", className = "io.flutter.embedding.android.FlutterView", bounds = UiRect(0, 0, 1080, 2400)),
            ),
            meanLuma = 120.0,
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = labeledScreen,
            onExecuteAction = { driver.snapshotToReturn = blindCanvasScreen },
        )
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.ClickNode(nodeId = 3, label = "Deals", intentReason = "Open Deals"),
                    spokenReply = "Opening Deals",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 90L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Inspected canvas screen."),
                    spokenReply = "Inspected canvas screen.",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 90L,
                    estimatedCostUsd = 0.0002,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("open deals and inspect canvas")
        advanceUntilIdle()
        job.join()

        // Never requested eager includeScreenshot=true on captureSnapshot.
        assertTrue(driver.captureIncludeScreenshotFlags.all { !it })
        // Step 1 (labeled screen) -> 0 vision calls (jpegBytes == null).
        assertNull(cloud.recordedCalls[0].snapshot.jpegBytes)
        // Step 2 (zero interactive nodes blind spot) -> 1 on-demand vision call (jpegBytes != null).
        assertEquals(1, driver.onDemandVisualCalls.size)
        assertNotNull(cloud.recordedCalls[1].snapshot.jpegBytes)
    }

    @Test
    fun piiRedactorScrubsTreeBeforeCloudAndPassesRedactionRectsToVision() = runTest {
        val piiBlindSpotScreen = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.console",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "OTP is 741928", bounds = UiRect(60, 220, 900, 320)),
                UiNode(id = 2, text = "Key sk-proj-9Xk2mNpQ7vR4tL8wZ1aB", bounds = UiRect(60, 360, 900, 460)),
            ),
            meanLuma = 120.0,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = piiBlindSpotScreen)
        val cloud = FakeCloudPlanner { _ ->
            CloudPlanResult(
                action = UiAction.FinishTask("Checked console."),
                spokenReply = "Checked console.",
                modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                transportMs = 15L,
                inferenceMs = 80L,
                estimatedCostUsd = 0.0002,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("check my console status")
        advanceUntilIdle()
        job.join()

        val sentNodes = cloud.recordedCalls.single().snapshot.nodes
        assertTrue(sentNodes.none { it.text.contains("741928") })
        assertTrue(sentNodes.none { it.text.contains("sk-proj-9Xk2mNpQ") })
        assertTrue(sentNodes.any { it.text.contains("[REDACTED_OTP]") })
        assertTrue(sentNodes.any { it.text.contains("[REDACTED_TOKEN]") })
        assertEquals(1, driver.onDemandVisualCalls.size)
        assertEquals(2, driver.onDemandVisualCalls.single().second.size)
    }

    @Test
    fun slowAsyncDeleteBlockedByIdempotencyLockAndNeverDoubleExecutes() = runTest {
        var fakeClock = 10_000L
        val docListSnap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.docs",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Draft Proposal", bounds = UiRect(40, 200, 700, 320), clickable = true, uid = "u_doc"),
                UiNode(id = 2, text = "Delete Draft", bounds = UiRect(740, 200, 1020, 320), clickable = true, uid = "u_del"),
            ),
            meanLuma = 120.0,
        )
        val deletedSnap = docListSnap.copy(
            generation = 2L,
            nodes = listOf(
                UiNode(id = 3, text = "No drafts remaining", bounds = UiRect(40, 200, 700, 320), clickable = false),
            ),
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(snapshotToReturn = docListSnap)
        val cloud = FakeCloudPlanner { call ->
            if (call.snapshot.nodes.any { it.id == 2 }) {
                CloudPlanResult(
                    action = UiAction.Tap(880, 260, nodeId = 2, label = "Delete Draft", intentReason = "Delete Draft"),
                    spokenReply = "Deleting draft",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Draft deleted cleanly."),
                    spokenReply = "Draft deleted cleanly.",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
            clockMs = { fakeClock },
            staleReobserveDelayMs = 10L,
        )

        // Step 1 triggers RequireConfirm for Delete Draft.
        val job = controller.submitUserCommand("delete the draft proposal")
        advanceUntilIdle()
        job.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        // Approve delete; backend is slow (2.5s), so screen still shows "Delete Draft" on Step 2!
        // Idempotency lock blocks duplicate execution on Step 2, waits, and never double-deletes.
        driver.waitForUiSettleBlock = { fakeClock += 2_500L }
        val approveJob = controller.approvePendingConfirm()
        advanceUntilIdle()
        approveJob.join()

        // Delete Draft must have been executed AT MOST ONCE even though the planner tried to delete again!
        assertEquals(1, driver.executedActions.size)
        assertTrue(
            "Expected H06 IDEMPOTENCY_GUARD step when planner retried slow delete",
            controller.snapshot.value.steps.any { it.routeBadge.contains("IDEMPOTENCY_GUARD") },
        )
        assertNotNull(deletedSnap)
    }

    @Test
    fun midBatchSurprisePopupAbortsStepTwoImmediately() = runTest {
        val searchSnap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.shop",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Search", bounds = UiRect(80, 180, 1000, 300), clickable = true, editable = true, windowLayer = 1, uid = "u_search"),
                UiNode(id = 2, text = "Cart", bounds = UiRect(880, 40, 1040, 140), clickable = true, windowLayer = 1, uid = "u_cart"),
            ),
            meanLuma = 120.0,
        )
        val popupSnap = searchSnap.copy(
            generation = 2L,
            nodes = listOf(
                UiNode(id = 99, text = "Allow notifications?", bounds = UiRect(100, 700, 980, 1300), clickable = true, windowLayer = 4, windowType = "SYSTEM", uid = "u_popup"),
            ) + searchSnap.nodes,
        )

        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = searchSnap,
            onExecuteAction = { action ->
                if (action is UiAction.Tap && action.nodeId == 1) {
                    // Surprise higher-layer popup appears right after step 1 tap!
                    driver.snapshotToReturn = popupSnap
                }
            },
        )
        val cloud = FakeCloudPlanner().apply {
            batchBlock = { call ->
                if (call.stepIndex == 1) {
                    CloudPlanBatch(
                        actions = listOf(
                            UiAction.Tap(540, 240, nodeId = 1, label = "Search", intentReason = "Focus Search"),
                            UiAction.TypeText(text = "running shoes", targetNodeId = 1, intentReason = "Type running shoes"),
                        ),
                        spokenReply = "Searching running shoes",
                        modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                        transportMs = 15L,
                        inferenceMs = 90L,
                        estimatedCostUsd = 0.0003,
                    )
                } else {
                    CloudPlanBatch(
                        actions = listOf(UiAction.FinishTask("Paused for popup.")),
                        spokenReply = "Paused for popup.",
                        modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                        transportMs = 15L,
                        inferenceMs = 80L,
                        estimatedCostUsd = 0.0002,
                    )
                }
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("search for running shoes in shop")
        advanceUntilIdle()
        job.join()

        // Step 1 Tap ran, Step 2 TypeText was ABORTED by MidBatchGuard!
        assertEquals(1, driver.executedActions.size)
        assertTrue(driver.executedActions.single() is UiAction.Tap)
        assertTrue(controller.snapshot.value.steps.any { it.routeBadge.contains("BATCH_ABORT") })
        assertTrue(cloud.recordedCalls[1].reflectionHint.orEmpty().contains("Mid-batch step 2 aborted"))
    }

    @Test
    fun resumableAskUserPreservesOriginalGoalAcrossMicTapAndAnswer() = runTest {
        val snap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.mail",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Alex Chen", bounds = UiRect(80, 300, 980, 420), clickable = true),
                UiNode(id = 2, text = "Alex Rivera", bounds = UiRect(80, 440, 980, 560), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = snap)
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.AskUser("Which Alex — Alex Chen or Alex Rivera?"),
                    spokenReply = "Which Alex — Alex Chen or Alex Rivera?",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Resumed goal for ${call.userCommand}."),
                    spokenReply = "Resumed goal for ${call.userCommand}.",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job1 = controller.submitUserCommand("email Q4 budget report to Alex")
        advanceUntilIdle()
        job1.join()
        assertNotNull(controller.infoPool.pendingAskUser)

        // User taps mic (startListeningSession) before speaking their answer — must NOT wipe pendingAskUser!
        controller.startListeningSession("Listening...")
        assertNotNull(controller.infoPool.pendingAskUser)

        val job2 = controller.submitUserCommand("Alex Chen")
        advanceUntilIdle()
        job2.join()

        // Step 2 must resume the ORIGINAL goal, with the user's answer in InfoPool!
        assertEquals(2, cloud.recordedCalls.size)
        assertEquals("email Q4 budget report to Alex", cloud.recordedCalls[1].userCommand)
        assertTrue(cloud.recordedCalls[1].context.infoPoolBlock.contains("Alex Chen"))
        assertEquals(
            AgentState.Listening("Resumed goal for email Q4 budget report to Alex.", isMicActive = false),
            controller.snapshot.value.state,
        )
    }

    @Test
    fun failureStreakBreakerEscalatesToFrontierVlmAndVisionAfterTwoFailures() = runTest {
        val labeledSnap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Submit Form", bounds = UiRect(100, 400, 500, 520), clickable = true),
                UiNode(id = 2, text = "Reset", bounds = UiRect(540, 400, 900, 520), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = labeledSnap).apply {
            executeActionResultOverride = {
                ActionResult(succeeded = false, message = "Gesture rejected", dispatchMs = 12L)
            }
        }
        val cloud = FakeCloudPlanner { call ->
            if (call.stepIndex <= 2) {
                CloudPlanResult(
                    action = UiAction.ClickNode(nodeId = 2, label = "Reset", intentReason = "Click Reset"),
                    spokenReply = "Clicking Reset",
                    modelId = call.context.preferredModelId ?: OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Switched strategy with frontier VLM."),
                    spokenReply = "Switched strategy with frontier VLM.",
                    modelId = call.context.preferredModelId ?: OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 120L,
                    estimatedCostUsd = 0.0004,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
            staleReobserveDelayMs = 0L,
        )

        val job = controller.submitUserCommand("reset the form fields")
        advanceUntilIdle()
        job.join()

        assertEquals(3, cloud.recordedCalls.size)
        // Step 1 & 2 on labeled screen: no vision escalation yet.
        assertNull(cloud.recordedCalls[0].context.preferredModelId)
        assertNull(cloud.recordedCalls[0].snapshot.jpegBytes)
        // Step 3 (after 2 consecutive failures on same state): escalated to qwen3.8-flash + vision + directive!
        assertEquals(OpenCodeGoModels.QWEN_VISION_MODEL, cloud.recordedCalls[2].context.preferredModelId)
        assertTrue(cloud.recordedCalls[2].context.failureStreakDirective.orEmpty().contains("STRATEGY SWITCH REQUIRED"))
        assertNotNull(cloud.recordedCalls[2].snapshot.jpegBytes)
        assertEquals(1, driver.onDemandVisualCalls.size)
    }

    @Test
    fun steerCancelsActiveCloudRequestAndRedirectsRunningGoal() = runTest {
        val gate = CompletableDeferred<Unit>()
        val snap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.travel",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Flights", bounds = UiRect(60, 200, 480, 320), clickable = true),
                UiNode(id = 2, text = "Trains", bounds = UiRect(540, 200, 980, 320), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = snap)
        val cloud = FakeCloudPlanner { call ->
            if (call.userCommand.contains("flight")) {
                gate.await()
                CloudPlanResult(
                    action = UiAction.Tap(270, 260, nodeId = 1, label = "Flights"),
                    spokenReply = "Flights",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Switched to booking train instead."),
                    spokenReply = "Switched to booking train instead.",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 15L,
                    inferenceMs = 80L,
                    estimatedCostUsd = 0.0002,
                )
            }
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val firstJob = controller.submitUserCommand("book a flight to Boston")
        testScheduler.runCurrent()

        val steeredJob = controller.steer("actually search trains to Boston instead")
        gate.complete(Unit)
        advanceUntilIdle()
        firstJob.join()
        steeredJob.join()

        assertTrue(cloud.cancelRequestCount >= 1)
        assertTrue(firstJob.isCancelled)
        assertEquals(0, driver.executedActions.size)
        assertEquals(
            AgentState.Listening("Switched to booking train instead.", isMicActive = false),
            controller.snapshot.value.state,
        )
        val steeredCall = cloud.recordedCalls.last()
        assertEquals("actually search trains to Boston instead", steeredCall.userCommand)
        assertTrue(steeredCall.context.infoPoolBlock.contains("Redirected mid-task"))
    }

    @Test
    fun safetyGateGuardsNewTypedUiActionVariantsCleanly() {
        val gate = SafetyGate()
        val snap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.shop",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Pay $49", bounds = UiRect(100, 1800, 980, 1940), clickable = true),
                UiNode(id = 2, text = "Items List", bounds = UiRect(0, 200, 1080, 1700), scrollable = true),
            ),
            overlayExclusionBounds = listOf(UiRect(900, 0, 1080, 200)),
        )

        // ClickNode undergoes irreversible check just like Tap.
        assertTrue(gate.evaluate(UiAction.ClickNode(1, "Pay $49"), snap, ExecutionMode.ACT) is SafetyDecision.RequireConfirm)
        // ClickNode self-click check on own app.
        assertTrue(
            gate.evaluate(UiAction.ClickNode(1, "Settings"), snap.copy(packageName = "com.skydive.mobile"), ExecutionMode.ACT)
                is SafetyDecision.Block,
        )
        // ScrollNode is mutating in GUIDE mode, allowed in ACT mode.
        assertTrue(gate.evaluate(UiAction.ScrollNode(2, ScrollDirection.DOWN), snap, ExecutionMode.GUIDE) is SafetyDecision.Block)
        assertEquals(SafetyDecision.Allow, gate.evaluate(UiAction.ScrollNode(2, ScrollDirection.DOWN), snap, ExecutionMode.ACT))
        // HideKeyboard, RefreshWebView, Remember are non-destructive and safe in ACT.
        assertEquals(SafetyDecision.Allow, gate.evaluate(UiAction.HideKeyboard(), snap, ExecutionMode.ACT))
        assertEquals(SafetyDecision.Allow, gate.evaluate(UiAction.RefreshWebView(), snap, ExecutionMode.ACT))
        assertEquals(SafetyDecision.Allow, gate.evaluate(UiAction.Remember("total=$49"), snap, ExecutionMode.ACT))
        // Dual verifier scope checks.
        assertTrue(gate.validateApprovalScope(UiAction.ClickNode(1, "Pay $49"), UiAction.ClickNode(1, "Pay $49")))
        assertFalse(gate.validateApprovalScope(UiAction.ClickNode(1, "Pay $49"), UiAction.ClickNode(2, "Pay $49")))
        assertTrue(gate.validateApprovalScope(UiAction.ScrollNode(2, ScrollDirection.DOWN), UiAction.ScrollNode(2, ScrollDirection.DOWN)))
        assertFalse(gate.validateApprovalScope(UiAction.ScrollNode(2, ScrollDirection.DOWN), UiAction.ScrollNode(2, ScrollDirection.UP)))
        assertTrue(gate.validateApprovalScope(UiAction.Remember("a"), UiAction.Remember("a")))
        assertFalse(gate.validateApprovalScope(UiAction.Remember("a"), UiAction.Remember("b")))
    }

    @Test
    fun doubleRedactionThroughDriverAndControllerPreservesPiiRedactionRectsForVision() = runTest {
        val rawBlindSpotScreen = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.console",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "OTP is 741928", bounds = UiRect(60, 220, 900, 320)),
                UiNode(id = 2, text = "Key sk-proj-9Xk2mNpQ7vR4tL8wZ1aB", bounds = UiRect(60, 360, 900, 460)),
            ),
            meanLuma = 120.0,
        )
        // Simulate AndroidDeviceDriver.captureSnapshot(false) pre-redacting the snapshot on pass 1!
        val firstPassRedacted = com.skydive.mobile.core.safety.PiiRedactor().redact(rawBlindSpotScreen)
        assertEquals(2, firstPassRedacted.redactionRects.size)

        val driver = FakeDeviceDriver(snapshotToReturn = firstPassRedacted.snapshot)
        val cloud = FakeCloudPlanner { _ ->
            CloudPlanResult(
                action = UiAction.FinishTask("Inspected console safely."),
                spokenReply = "Inspected console safely.",
                modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                transportMs = 15L,
                inferenceMs = 80L,
                estimatedCostUsd = 0.0002,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        val job = controller.submitUserCommand("check my console status")
        advanceUntilIdle()
        job.join()

        assertEquals(1, driver.onDemandVisualCalls.size)
        val passedRects = driver.onDemandVisualCalls.single().second
        assertEquals(firstPassRedacted.redactionRects, passedRects)
    }

    @Test
    fun generationGuardPreventsOrphanedSubmitOrApproveAfterHardStopSteerOrSecureScreen() = runTest {
        val payNode = UiNode(
            id = 9,
            text = "Pay $25",
            bounds = UiRect(100, 1200, 900, 1360),
            clickable = true,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = defaultSnapshot(extraNodes = listOf(payNode)))
        val cloud = FakeCloudPlanner { _ ->
            CloudPlanResult(
                action = UiAction.Tap(500, 1280, nodeId = 9, label = "Pay $25"),
                spokenReply = "Ready to pay $25",
                modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                transportMs = 20L,
                inferenceMs = 80L,
                estimatedCostUsd = 0.0005,
            )
        }
        val controller = AgentSessionController(
            driver = driver,
            cloudPlanner = cloud,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
        )

        // 1. Queued submitUserCommand immediately cancelled by hardStop before dispatcher runs -> NEVER resurrects.
        val orphanedSubmit = controller.submitUserCommand("tap settings")
        controller.hardStop("Immediate stop before launch")
        advanceUntilIdle()
        orphanedSubmit.join()

        assertEquals(0, driver.executedActions.size)
        assertEquals(0, cloud.callCount)
        assertEquals(AgentState.UserOverride("Immediate stop before launch"), controller.snapshot.value.state)

        // 2. Reach AwaitingConfirm, then approvePendingConfirm immediately followed by hardStop -> NEVER executes.
        val confirmJob = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        confirmJob.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        val orphanedApprove = controller.approvePendingConfirm()
        controller.hardStop("Stopped right after approve")
        advanceUntilIdle()
        orphanedApprove.join()

        assertEquals(0, driver.executedActions.size)
        assertEquals(AgentState.UserOverride("Stopped right after approve"), controller.snapshot.value.state)

        // 3. Reach AwaitingConfirm, then approvePendingConfirm immediately followed by handleSecureScreen -> stays SecurePaused.
        val confirmJob2 = controller.submitUserCommand("send $25 to alex")
        advanceUntilIdle()
        confirmJob2.join()
        assertTrue(controller.snapshot.value.state is AgentState.AwaitingConfirm)

        val orphanedApprove2 = controller.approvePendingConfirm()
        controller.handleSecureScreen("com.hdfc.bank", "Banking app opened")
        advanceUntilIdle()
        orphanedApprove2.join()

        assertEquals(0, driver.executedActions.size)
        assertEquals(
            AgentState.SecurePaused("com.hdfc.bank", "Banking app opened"),
            controller.snapshot.value.state,
        )

        // 4. Queued submitUserCommand immediately followed by steer -> only steered command executes.
        val queuedOrig = controller.submitUserCommand("tap settings")
        val steered = controller.steer("go home")
        advanceUntilIdle()
        queuedOrig.join()
        steered.join()

        assertEquals(1, driver.executedActions.size)
        assertTrue(driver.executedActions.single() is UiAction.GoHome)
    }

    @Test
    fun consecutiveScrollsWithMutatingIntentReasonAndChangedUiAllowActionsNeverStall() = runTest {
        var fakeClock = 10_000L
        val scrollSnap1 = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.list",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Item A", bounds = UiRect(40, 200, 980, 320), clickable = true),
                UiNode(id = 2, text = "Item B", bounds = UiRect(40, 360, 980, 480), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val scrollSnap2 = scrollSnap1.copy(
            generation = 2L,
            nodes = listOf(
                UiNode(id = 1, text = "Item C", bounds = UiRect(40, 200, 980, 320), clickable = true),
                UiNode(id = 2, text = "Item D", bounds = UiRect(40, 360, 980, 480), clickable = true),
            ),
        )
        val scrollSnap3 = scrollSnap1.copy(
            generation = 3L,
            nodes = listOf(
                UiNode(id = 1, text = "Search Box", bounds = UiRect(40, 200, 980, 320), editable = true, uid = "u_query"),
                UiNode(id = 2, text = "Result 0", bounds = UiRect(40, 360, 980, 480), clickable = true),
            ),
        )
        val searchResult1 = scrollSnap3.copy(
            generation = 4L,
            nodes = listOf(
                UiNode(id = 1, text = "Search Box", bounds = UiRect(40, 200, 980, 320), editable = true, uid = "u_query"),
                UiNode(id = 2, text = "Result 1", bounds = UiRect(40, 360, 980, 480), clickable = true),
            ),
        )
        val searchResult2 = scrollSnap3.copy(
            generation = 5L,
            nodes = listOf(
                UiNode(id = 1, text = "Search Box", bounds = UiRect(40, 200, 980, 320), editable = true, uid = "u_query"),
                UiNode(id = 2, text = "Result 2", bounds = UiRect(40, 360, 980, 480), clickable = true),
            ),
        )

        var execStep = 0
        lateinit var driver: FakeDeviceDriver
        driver = FakeDeviceDriver(
            snapshotToReturn = scrollSnap1,
            onExecuteAction = {
                execStep++
                fakeClock += 200L // Within 5s cooldown!
                driver.snapshotToReturn = when (execStep) {
                    1 -> scrollSnap2
                    2 -> scrollSnap3
                    3 -> searchResult1
                    else -> searchResult2
                }
            },
        )
        val cloud = FakeCloudPlanner { call ->
            when (call.stepIndex) {
                1, 2 -> CloudPlanResult(
                    action = UiAction.Scroll(ScrollDirection.DOWN, intentReason = "Scroll to find Delete button"),
                    spokenReply = "Scrolling",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 10L,
                    inferenceMs = 50L,
                    estimatedCostUsd = 0.0002,
                )
                3, 4 -> CloudPlanResult(
                    // TypeText(submit=true) is SafetyDecision.Allow + MutatingCategory.SUBMIT:
                    // Step 4 runs within 5s AFTER UI changed -> must release & allow, NOT spin!
                    action = UiAction.TypeText(text = "weather", submit = true, targetNodeId = 1, intentReason = "Search weather"),
                    spokenReply = "Searching",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 10L,
                    inferenceMs = 50L,
                    estimatedCostUsd = 0.0002,
                )
                else -> CloudPlanResult(
                    action = UiAction.FinishTask("Completed consecutive scrolls and submits."),
                    spokenReply = "Completed consecutive scrolls and submits.",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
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
            clockMs = { fakeClock },
            staleReobserveDelayMs = 10L,
        )

        val job = controller.submitUserCommand("scroll down the list and search weather twice")
        advanceUntilIdle()
        job.join()

        assertEquals(4, driver.executedActions.size)
        assertTrue(driver.executedActions[0] is UiAction.Scroll)
        assertTrue(driver.executedActions[1] is UiAction.Scroll)
        assertTrue(driver.executedActions[2] is UiAction.TypeText)
        assertTrue(driver.executedActions[3] is UiAction.TypeText)
        assertFalse(controller.snapshot.value.steps.any { it.routeBadge.contains("IDEMPOTENCY_GUARD") })
        assertEquals(
            AgentState.Listening("Completed consecutive scrolls and submits.", isMicActive = false),
            controller.snapshot.value.state,
        )
    }

    @Test
    fun steerAfterAskUserClearsPendingAskUserAndExpiredAskUserDiscardsStaleGoal() = runTest {
        var fakeClock = 10_000L
        val snap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.mail",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "Alex Chen", bounds = UiRect(80, 300, 980, 420), clickable = true),
                UiNode(id = 2, text = "Alex Rivera", bounds = UiRect(80, 440, 980, 560), clickable = true),
            ),
            meanLuma = 120.0,
        )
        val driver = FakeDeviceDriver(snapshotToReturn = snap)
        val cloud = FakeCloudPlanner { call ->
            if (call.userCommand.contains("Alex") && call.stepIndex == 1) {
                CloudPlanResult(
                    action = UiAction.AskUser("Which Alex?"),
                    spokenReply = "Which Alex?",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
                    transportMs = 10L,
                    inferenceMs = 50L,
                    estimatedCostUsd = 0.0002,
                )
            } else {
                CloudPlanResult(
                    action = UiAction.FinishTask("Handled: ${call.userCommand}"),
                    spokenReply = "Handled: ${call.userCommand}",
                    modelId = OpenCodeGoModels.DEFAULT_VISION_MODEL,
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
            clockMs = { fakeClock },
        )

        // Part 1: AskUser -> steer("go home") MUST clear pendingAskUser so subsequent command is NOT hijacked!
        val askJob1 = controller.submitUserCommand("email Q4 budget report to Alex")
        advanceUntilIdle()
        askJob1.join()
        assertNotNull(controller.infoPool.pendingAskUser)

        val steerJob = controller.steer("go home")
        advanceUntilIdle()
        steerJob.join()
        assertNull("steer() must clear pendingAskUser immediately", controller.infoPool.pendingAskUser)
        assertTrue(driver.executedActions.last() is UiAction.GoHome)

        val unrelatedJob = controller.submitUserCommand("check weather in Tokyo")
        advanceUntilIdle()
        unrelatedJob.join()
        assertEquals("check weather in Tokyo", cloud.recordedCalls.last().userCommand)
        assertEquals(
            AgentState.Listening("Handled: check weather in Tokyo", isMicActive = false),
            controller.snapshot.value.state,
        )

        // Part 2: AskUser -> >3 min TTL expires -> subsequent command is NOT hijacked!
        val askJob2 = controller.submitUserCommand("email Q4 budget report to Alex")
        advanceUntilIdle()
        askJob2.join()
        assertNotNull(controller.infoPool.pendingAskUser)

        fakeClock += InfoPool.DEFAULT_PENDING_ASK_USER_TTL_MS + 1_000L
        val afterTtlJob = controller.submitUserCommand("open calendar and check Friday")
        advanceUntilIdle()
        afterTtlJob.join()
        assertNull(controller.infoPool.pendingAskUser)
        assertEquals("open calendar and check Friday", cloud.recordedCalls.last().userCommand)
        assertEquals(
            AgentState.Listening("Handled: open calendar and check Friday", isMicActive = false),
            controller.snapshot.value.state,
        )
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
