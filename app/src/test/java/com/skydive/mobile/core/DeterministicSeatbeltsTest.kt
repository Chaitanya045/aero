package com.skydive.mobile.core

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.state.AppCatalogEntry
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import com.skydive.mobile.core.state.BatchAbortReason
import com.skydive.mobile.core.state.FailureStreakBreaker
import com.skydive.mobile.core.state.IdempotencyDecision
import com.skydive.mobile.core.state.InfoPool
import com.skydive.mobile.core.state.MidBatchGuard
import com.skydive.mobile.core.state.MutatingActionIdempotencyLock
import com.skydive.mobile.core.state.MutatingCategory
import com.skydive.mobile.core.state.StructuralUiSettle
import com.skydive.mobile.core.state.TargetMatchStrategy
import com.skydive.mobile.core.state.TargetResolver
import com.skydive.mobile.core.state.TargetSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeterministicSeatbeltsTest {

    private fun snap(
        packageName: String = "com.example.notes",
        nodes: List<UiNode>,
        frameHash: Long? = 111L,
        generation: Long = 1L,
    ): ScreenSnapshot = ScreenSnapshot(
        generation = generation,
        timestampMs = generation * 1000L,
        packageName = packageName,
        screenWidth = 1080,
        screenHeight = 2400,
        nodes = nodes,
        frameHash = frameHash,
    )

    @Test
    fun structuralUiSettleIgnoresFrameHashClockBatteryAndFocusButDetectsRealChanges() {
        val settle = StructuralUiSettle()

        val s1 = snap(
            frameHash = 1001L,
            generation = 1L,
            nodes = listOf(
                UiNode(id = 1, text = "12:34 PM", bounds = UiRect(20, 10, 180, 60)),
                UiNode(id = 2, text = "Battery 87%", bounds = UiRect(900, 10, 1060, 60)),
                UiNode(id = 3, text = "Updated 2 min ago", bounds = UiRect(40, 120, 400, 180)),
                UiNode(id = 4, text = "Search notes", bounds = UiRect(40, 200, 1040, 320), editable = true, focused = false),
                UiNode(id = 5, text = "Delete Draft", bounds = UiRect(100, 1800, 980, 1940), clickable = true),
            ),
        )
        val s2 = snap(
            frameHash = 999999L, // Animated video / spinner frameHash changed
            generation = 2L,
            nodes = listOf(
                UiNode(id = 1, text = "12:35 PM", bounds = UiRect(20, 10, 180, 60)),
                UiNode(id = 2, text = "Battery 86%", bounds = UiRect(900, 10, 1060, 60)),
                UiNode(id = 3, text = "Updated 3 min ago", bounds = UiRect(40, 120, 400, 180)),
                UiNode(id = 4, text = "Search notes", bounds = UiRect(40, 200, 1040, 320), editable = true, focused = true),
                UiNode(id = 5, text = "Delete Draft", bounds = UiRect(100, 1800, 980, 1940), clickable = true),
            ),
        )

        // Old v0.4.0 fingerprint breaks because frameHash differs.
        assertNotEquals(s1.fingerprint(), s2.fingerprint())

        // New structural SHA-256 settle ignores clock, battery, focus, and frameHash.
        assertTrue(settle.isSettled(s1, s2))
        assertEquals(settle.structuralDigest(s1), settle.structuralDigest(s2))

        // Real structural change (button label updated) MUST change digest.
        val s3 = s2.copy(
            nodes = s2.nodes.dropLast(1) + UiNode(
                id = 5,
                text = "Draft Deleted",
                bounds = UiRect(100, 1800, 980, 1940),
                clickable = false,
            ),
        )
        assertTrue(settle.hasScreenChanged(s2, s3))
        assertFalse(settle.isSettled(s2, s3))
    }

    @Test
    fun mutatingActionIdempotencyLockBlocksSlow2500msDoubleDeleteTrap() {
        var now = 10_000L
        val lock = MutatingActionIdempotencyLock(cooldownMs = 5_000L, clockMs = { now })
        val settle = StructuralUiSettle()

        val beforeDelete = snap(
            packageName = "com.example.docs",
            nodes = listOf(
                UiNode(id = 1, text = "Old Draft", bounds = UiRect(60, 400, 700, 500)),
                UiNode(id = 2, text = "Delete", uid = "u_delete_btn", bounds = UiRect(760, 400, 1020, 500), clickable = true),
            ),
        )
        val digest = settle.structuralDigest(beforeDelete)

        // First delete accepted and recorded.
        assertEquals(
            IdempotencyDecision.Allow,
            lock.checkExecution("com.example.docs", "u_delete_btn", "tap:delete", digest),
        )
        lock.recordAccepted(
            packageName = "com.example.docs",
            targetUidOrLabel = "u_delete_btn",
            actionSignature = "tap:delete",
            preActionDigest = digest,
            category = MutatingCategory.DELETE,
        )

        // At +2500ms, slow backend has not finished yet -> UI unchanged -> MUST BLOCK blind double-delete!
        now += 2_500L
        val secondAttempt = lock.checkExecution("com.example.docs", "u_delete_btn", "tap:delete", digest)
        assertTrue(secondAttempt is IdempotencyDecision.Blocked)
        val blocked = secondAttempt as IdempotencyDecision.Blocked
        assertTrue(blocked.uiUnchanged)
        assertTrue(blocked.requireWaitOrConfirm)
        assertEquals(2_500L, blocked.remainingCooldownMs)

        // Explicit user confirmation releases lock immediately.
        lock.releaseOnExplicitConfirm("com.example.docs", "u_delete_btn", "tap:delete")
        assertEquals(
            IdempotencyDecision.Allow,
            lock.checkExecution("com.example.docs", "u_delete_btn", "tap:delete", digest),
        )

        // Re-record and verify automatic expiry after cooldown window (5000ms).
        lock.recordAccepted("com.example.docs", "u_delete_btn", "tap:delete", digest, MutatingCategory.DELETE)
        now += 5_001L
        assertEquals(
            IdempotencyDecision.Allow,
            lock.checkExecution("com.example.docs", "u_delete_btn", "tap:delete", digest),
        )
    }

    @Test
    fun targetResolverSnapsByViewIdLabelAndNearestInteractiveCoordinateDrift() {
        val resolver = TargetResolver()
        val snapshot = snap(
            packageName = "com.example.mail",
            nodes = listOf(
                UiNode(
                    id = 1,
                    text = "Archive",
                    viewId = "com.example.mail:id/btn_archive",
                    bounds = UiRect(100, 1800, 420, 1940),
                    clickable = true,
                    uid = "u_archive",
                ),
                UiNode(
                    id = 2,
                    text = "Reply",
                    viewId = "com.example.mail:id/btn_reply",
                    bounds = UiRect(600, 1800, 960, 1940),
                    clickable = true,
                    uid = "u_reply",
                ),
                UiNode(
                    id = 3,
                    text = "",
                    hint = "Type your reply",
                    viewId = "com.example.mail:id/input_reply",
                    bounds = UiRect(60, 1500, 1020, 1680),
                    editable = true,
                    uid = "u_input",
                ),
            ),
        )

        // 1. viewId + text match.
        val byViewAndText = resolver.resolve(
            snapshot,
            TargetSpec(viewId = "btn_archive", label = "Archive"),
        )
        assertNotNull(byViewAndText)
        assertEquals(TargetMatchStrategy.VIEW_ID_AND_TEXT, byViewAndText!!.strategy)
        assertEquals(260, byViewAndText.pixelCenterX)
        assertEquals(1870, byViewAndText.pixelCenterY)

        // 2. Hint exact label match.
        val byHint = resolver.resolve(snapshot, TargetSpec(label = "Type your reply"))
        assertNotNull(byHint)
        assertEquals(TargetMatchStrategy.EXACT_LABEL, byHint!!.strategy)
        assertEquals("u_input", byHint.node.uid)

        // 3. Nearest interactive snap repairs VLM coordinate drift (~35 normalized units off Reply button).
        // Reply bounds (600,1800,960,1940) -> norm (555,749,888,808), center (721,778).
        val byDrift = resolver.resolve(snapshot, TargetSpec(normX = 720, normY = 840))
        assertNotNull(byDrift)
        assertEquals(TargetMatchStrategy.NEAREST_INTERACTIVE, byDrift!!.strategy)
        assertEquals("u_reply", byDrift.node.uid)
        assertEquals(780, byDrift.pixelCenterX)
        assertEquals(1870, byDrift.pixelCenterY)

        // 4. Coordinates way out of tolerance do not snap to unrelated button.
        val tooFar = resolver.resolve(snapshot, TargetSpec(normX = 50, normY = 50), maxNormDistance = 80.0)
        assertNull(tooFar)
    }

    @Test
    fun midBatchGuardAbortsImmediatelyOnSurprisePopupPackageChangeOrMissingUid() {
        val searchField = UiNode(
            id = 1,
            text = "Search",
            bounds = UiRect(80, 180, 1000, 300),
            editable = true,
            windowLayer = 1,
            windowType = "APPLICATION",
            uid = "u_search_box",
        )
        val before = snap(packageName = "com.example.shop", nodes = listOf(searchField))

        // Case A: Safe continuation (same package, same layer, target uid present & steady).
        val afterSafe = snap(
            packageName = "com.example.shop",
            nodes = listOf(searchField.copy(focused = true)),
        )
        assertNull(MidBatchGuard.shouldAbortBatch(before, afterSafe, "u_search_box", "com.example.shop"))

        // Case B (H01): Surprise higher-layer promo popup appears between tap and type_text!
        val popupNode = UiNode(
            id = 99,
            text = "Get 20% off! Enter email",
            bounds = UiRect(80, 700, 1000, 1400),
            editable = true,
            windowLayer = 3,
            windowType = "APPLICATION",
            uid = "u_promo_popup",
        )
        val afterPopup = snap(packageName = "com.example.shop", nodes = listOf(popupNode, searchField))
        val popupAbort = MidBatchGuard.shouldAbortBatch(before, afterPopup, "u_search_box", "com.example.shop")
        assertTrue(popupAbort is BatchAbortReason.HigherLayerPopupInserted)

        // Case C: Foreground package changed unexpectedly.
        val afterPkgSwitch = snap(packageName = "com.android.chrome", nodes = listOf(searchField))
        val pkgAbort = MidBatchGuard.shouldAbortBatch(before, afterPkgSwitch, "u_search_box", "com.example.shop")
        assertTrue(pkgAbort is BatchAbortReason.PackageChanged)

        // Case D: Expected target UID disappeared mid-batch.
        val afterDisappeared = snap(
            packageName = "com.example.shop",
            nodes = listOf(
                UiNode(id = 2, text = "Different Screen", bounds = UiRect(80, 180, 1000, 300), uid = "u_other"),
            ),
        )
        val missingAbort = MidBatchGuard.shouldAbortBatch(before, afterDisappeared, "u_search_box", "com.example.shop")
        assertTrue(missingAbort is BatchAbortReason.TargetUidMissing)
    }

    @Test
    fun failureStreakBreakerEscalatesAtStreak2AndResetsOnSuccess() {
        val breaker = FailureStreakBreaker(escalationThreshold = 2)

        val firstFail = breaker.recordOutcome("tap", "no_ui_change digest=abc123 after 350ms", succeeded = false)
        assertEquals(1, firstFail.streakCount)
        assertFalse(firstFail.forceSwitch)
        assertFalse(firstFail.escalateToFrontierVlm)

        // Same normalized tool + error (with different ms timing) -> streak == 2 -> escalate!
        val secondFail = breaker.recordOutcome("TAP", "no_ui_change digest=abc123 after 420ms", succeeded = false)
        assertEquals(2, secondFail.streakCount)
        assertTrue(secondFail.forceSwitch)
        assertTrue(secondFail.escalateToFrontierVlm)
        assertTrue(secondFail.promptDirective.contains("STRATEGY SWITCH REQUIRED"))

        // Success clears streak cleanly.
        val recovered = breaker.recordOutcome("scroll", "ok", succeeded = true)
        assertEquals(0, recovered.streakCount)
        assertFalse(recovered.forceSwitch)
        assertEquals(0, breaker.currentStreak())
    }

    @Test
    fun infoPoolPreservesGoalAcrossAskUserResumptionAndRetainsOnlyLatestImages() {
        val pool = InfoPool()
        pool.startTask(
            goal = "Send $25 lunch split to Alex on Splitwise",
            planSteps = listOf("Open Splitwise", "Pick Alex", "Enter $25 and confirm"),
        )
        pool.setInstalledAppCatalog(
            listOf(
                AppCatalogEntry("Splitwise", "com.Splitwise.SplitwiseMobile", listOf("splitwise://")),
                AppCatalogEntry("Maps", "com.google.android.apps.maps", listOf("geo:")),
            ),
        )
        pool.recordStep(1, "Open Splitwise", "Opened home screen", "com.Splitwise.SplitwiseMobile")

        // Pause for AskUser without wiping goal or plan.
        val pending = pool.pauseForUserQuestion(
            question = "Which Alex: Alex Chen or Alex Rivera?",
            stepIndex = 2,
            packageName = "com.Splitwise.SplitwiseMobile",
            nowMs = 5000L,
        )
        assertEquals("Send $25 lunch split to Alex on Splitwise", pending.originalGoal)
        assertNotNull(pool.pendingAskUser)

        // Resume with user's answer.
        val resumed = pool.resumeFromUserAnswer("Alex Chen")
        assertNotNull(resumed)
        assertEquals("Send $25 lunch split to Alex on Splitwise", resumed!!.restoredGoal)
        assertEquals("Send $25 lunch split to Alex on Splitwise", pool.goal)
        assertNull(pool.pendingAskUser)
        assertTrue(pool.importantNotes.any { it.contains("Alex Chen") })

        val promptBlock = pool.toPromptBlock()
        assertTrue(promptBlock.contains("Goal: Send $25 lunch split to Alex on Splitwise"))
        assertTrue(promptBlock.contains("Alex Chen"))
        assertTrue(promptBlock.contains("Splitwise(com.Splitwise.SplitwiseMobile"))

        // O(1) sliding image window retains only the latest image index.
        assertEquals(setOf(7), pool.retainLatestImageIndices(listOf(1, 3, 5, 7), maxRetainedImages = 1))
        assertEquals(setOf(5, 7), pool.retainLatestImageIndices(listOf(1, 3, 5, 7), maxRetainedImages = 2))
        assertTrue(pool.retainLatestImageIndices(emptyList(), maxRetainedImages = 1).isEmpty())
    }

    @Test
    fun targetResolverHonorsNodeIdAndPreservesPopupZOrderOverLowerLayerNodes() {
        val resolver = TargetResolver()
        // Popup button at layer 3 contains norm (500, 500) with center at (583, 500);
        // Background button at layer 1 ALSO contains norm (500, 500) with center right at (500, 500)!
        val popupBtn = UiNode(
            id = 42,
            text = "Popup Confirm",
            bounds = UiRect(450, 1100, 810, 1300), // norm approx (416, 458, 749, 541), center (582, 499)
            clickable = true,
            windowLayer = 3,
            uid = "u_popup_confirm",
        )
        val bgBtn = UiNode(
            id = 7,
            text = "Background Action",
            bounds = UiRect(480, 1140, 600, 1260), // norm approx (444, 475, 555, 524), center (499, 499)
            clickable = true,
            windowLayer = 1,
            uid = "u_bg_action",
        )
        val farBgBtn = UiNode(
            id = 9,
            text = "Bottom Bar",
            bounds = UiRect(100, 2100, 400, 2300), // norm approx (92, 874, 370, 957)
            clickable = true,
            windowLayer = 1,
            uid = "u_bottom_bar",
        )
        val snapshot = snap(
            packageName = "com.example.shop",
            nodes = listOf(bgBtn, popupBtn, farBgBtn),
        )

        // 1. TargetSpec.nodeId must be honored directly.
        val byNodeId = resolver.resolve(snapshot, TargetSpec(nodeId = 42))
        assertNotNull(byNodeId)
        assertEquals(TargetMatchStrategy.NODE_ID, byNodeId!!.strategy)
        assertEquals(42, byNodeId.node.id)

        // 2. When tapping inside overlapping popup & background buttons, higher-layer popup MUST win
        // even though the lower-layer background button's center is closer to (500, 500).
        val overlappingHit = resolver.resolve(snapshot, TargetSpec(normX = 500, normY = 500))
        assertNotNull(overlappingHit)
        assertEquals(TargetMatchStrategy.NEAREST_INTERACTIVE, overlappingHit!!.strategy)
        assertEquals("u_popup_confirm", overlappingHit.node.uid)

        // 3. When tapping directly on a far-away lower-layer button (>20 norm units closer than popup),
        // the lower-layer button should win cleanly.
        val farHit = resolver.resolve(snapshot, TargetSpec(normX = 200, normY = 910))
        assertNotNull(farHit)
        assertEquals("u_bottom_bar", farHit!!.node.uid)
    }

    @Test
    fun idempotencyLockHandlesBackwardClockJumpMultilingualVerbsAndConcurrentAccess() {
        // 1. Backward clock jump (elapsed < 0) must be treated as expired, never deadlocking the lock.
        var now = 20_000L
        val lock = MutatingActionIdempotencyLock(cooldownMs = 5_000L, clockMs = { now })
        lock.recordAccepted("com.example.docs", "u_del", "tap:delete", "digest_1", MutatingCategory.DELETE)
        now = 10_000L // Clock jumped backward by 10 seconds!
        assertEquals(
            IdempotencyDecision.Allow,
            lock.checkExecution("com.example.docs", "u_del", "tap:delete", "digest_1"),
        )

        // 2. Multilingual & Yen mutating verb classification.
        assertEquals(MutatingCategory.PAYMENT, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "¥1200")))
        assertEquals(MutatingCategory.PAYMENT, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "भुगतान करें")))
        assertEquals(MutatingCategory.DELETE, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "हटाएं")))
        assertEquals(MutatingCategory.SEND, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "भेजें")))
        assertEquals(MutatingCategory.PAYMENT, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "Pagar")))
        assertEquals(MutatingCategory.DELETE, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "Eliminar")))
        assertEquals(MutatingCategory.PAYMENT, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "Payer")))
        assertEquals(MutatingCategory.DELETE, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "Supprimer")))
        assertEquals(MutatingCategory.PAYMENT, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "Bezahlen")))
        assertEquals(MutatingCategory.DELETE, MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(0, 0, label = "Löschen")))

        // 3. Thread-safety smoke check across MutatingActionIdempotencyLock, FailureStreakBreaker, and InfoPool.
        val defaultClockLock = MutatingActionIdempotencyLock(cooldownMs = 5_000L)
        val breaker = FailureStreakBreaker()
        val pool = InfoPool()
        pool.startTask("Concurrent verification", listOf("Step 1", "Step 2"))

        val executor = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { t ->
                Callable {
                    repeat(50) { i ->
                        defaultClockLock.recordAccepted("pkg", "u_$t", "tap", "d_$i", MutatingCategory.DELETE)
                        defaultClockLock.checkExecution("pkg", "u_$t", "tap", "d_$i")
                        breaker.recordOutcome("tap", "err_$i", succeeded = (i % 5 == 0))
                        pool.recordStep(i, "action_$t", "ok", "pkg")
                        pool.addNote("note_${t}_$i")
                        pool.toPromptBlock()
                    }
                    true
                }
            }
            val results = executor.invokeAll(tasks).map { it.get() }
            assertTrue(results.all { it })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun idempotencyLockIgnoresNonMutatingNavigationActionsEvenWithMutatingIntentReasons() {
        val nonMutatingActions = listOf(
            UiAction.Scroll(ScrollDirection.DOWN, intentReason = "Scroll to find Delete button"),
            UiAction.ScrollNode(nodeId = 2, direction = ScrollDirection.DOWN, intentReason = "Scroll list to Pay button"),
            UiAction.GoBack(intentReason = "Go back from Delete screen"),
            UiAction.GoHome(intentReason = "Return home after Send"),
            UiAction.OpenApp("PayPal", intentReason = "Open PayPal to pay invoice"),
            UiAction.HideKeyboard(intentReason = "Hide keyboard before Submit"),
            UiAction.RefreshWebView(intentReason = "Refresh payment checkout"),
            UiAction.Remember("Remember to delete draft", intentReason = "Save delete note"),
            UiAction.Wait(500L, intentReason = "Wait for send confirmation"),
            UiAction.AskUser("Should I delete this?", intentReason = "Confirm delete"),
            UiAction.FinishTask("Payment completed", intentReason = "Finish payment"),
            UiAction.SpeakOnly("Ready to submit", intentReason = "Speak submit"),
            UiAction.GuideHighlight(UiRect(10, 10, 100, 100), "Delete", "Tap Delete", intentReason = "Highlight Delete"),
            UiAction.Stop(reason = "Cancelled delete"),
            UiAction.TypeText(text = "delete everything", submit = false, intentReason = "Type delete query"),
        )
        for (action in nonMutatingActions) {
            assertNull(
                "Expected non-mutating action $action to classify as null",
                MutatingActionIdempotencyLock.classifyMutatingAction(action, targetLabel = "Delete Pay Send Submit"),
            )
        }

        // Mutating action variants MUST still be classified accurately.
        assertEquals(
            MutatingCategory.DELETE,
            MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Tap(100, 100, label = "Delete")),
        )
        assertEquals(
            MutatingCategory.PAYMENT,
            MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.ClickNode(1, label = "Pay $25")),
        )
        assertEquals(
            MutatingCategory.DELETE,
            MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.LongPress(100, 100, intentReason = "Long press Delete")),
        )
        assertEquals(
            MutatingCategory.DELETE,
            MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.Swipe(900, 400, 100, 400, intentReason = "Swipe to delete item")),
        )
        assertEquals(
            MutatingCategory.SUBMIT,
            MutatingActionIdempotencyLock.classifyMutatingAction(UiAction.TypeText("hello", submit = true)),
        )
    }

    @Test
    fun infoPoolClearPendingAskUserAndTtlExpiryDiscardStaleQuestions() {
        val pool = InfoPool()
        pool.startTask("Email Q4 report to Alex")
        pool.pauseForUserQuestion(
            question = "Which Alex?",
            stepIndex = 1,
            packageName = "com.example.mail",
            nowMs = 10_000L,
        )
        assertNotNull(pool.pendingAskUser)

        // Explicit clearPendingAskUser wipes pendingAskUser without touching goal.
        pool.clearPendingAskUser()
        assertNull(pool.pendingAskUser)
        assertEquals("Email Q4 report to Alex", pool.goal)

        // Fresh consume within 180s TTL succeeds and clears pendingAskUser.
        pool.pauseForUserQuestion("Which Alex?", stepIndex = 1, packageName = "com.example.mail", nowMs = 10_000L)
        val fresh = pool.consumePendingAskUserIfFresh(nowMs = 10_000L + InfoPool.DEFAULT_PENDING_ASK_USER_TTL_MS)
        assertNotNull(fresh)
        assertEquals("Which Alex?", fresh!!.question)
        assertNull(pool.pendingAskUser)

        // Expired (> 180s TTL) returns null AND clears pendingAskUser.
        pool.pauseForUserQuestion("Which Alex?", stepIndex = 1, packageName = "com.example.mail", nowMs = 10_000L)
        val expired = pool.consumePendingAskUserIfFresh(nowMs = 10_000L + InfoPool.DEFAULT_PENDING_ASK_USER_TTL_MS + 1L)
        assertNull(expired)
        assertNull(pool.pendingAskUser)
    }
}
