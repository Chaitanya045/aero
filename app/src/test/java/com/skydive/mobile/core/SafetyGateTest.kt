package com.skydive.mobile.core.router

import com.skydive.mobile.core.model.ExecutionMode
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGateTest {

    private val gate = SafetyGate()

    private fun baseSnapshot(
        packageName: String = "com.example.shop",
        nodes: List<UiNode> = emptyList(),
        meanLuma: Double? = 128.0,
        isSecureScreen: Boolean = false,
        overlayBounds: List<UiRect> = emptyList(),
    ): ScreenSnapshot = ScreenSnapshot(
        generation = 1L,
        timestampMs = 1000L,
        packageName = packageName,
        screenWidth = 1080,
        screenHeight = 2400,
        nodes = nodes,
        meanLuma = meanLuma,
        isSecureScreen = isSecureScreen,
        overlayExclusionBounds = overlayBounds,
    )

    @Test
    fun pausesOnFlagSecureBlackFramePasswordFieldAndBankingApp() {
        val tap = UiAction.Tap(200, 300, label = "Continue")

        val flagSecure = gate.evaluate(tap, baseSnapshot(isSecureScreen = true), ExecutionMode.ACT)
        assertTrue(flagSecure is SafetyDecision.PauseSecure)

        val blackFrame = gate.evaluate(tap, baseSnapshot(meanLuma = 0.8), ExecutionMode.ACT)
        assertTrue(blackFrame is SafetyDecision.PauseSecure)

        val passwordSnapshot = baseSnapshot(
            nodes = listOf(
                UiNode(
                    id = 1,
                    text = "PIN",
                    bounds = UiRect(100, 100, 500, 200),
                    editable = true,
                    isPassword = true,
                ),
            ),
        )
        val passwordDecision = gate.evaluate(tap, passwordSnapshot, ExecutionMode.ACT)
        assertTrue(passwordDecision is SafetyDecision.PauseSecure)

        val bankDecision = gate.evaluate(
            tap,
            baseSnapshot(packageName = "com.vaultbank.mobile"),
            ExecutionMode.ACT,
        )
        assertTrue(bankDecision is SafetyDecision.PauseSecure)
    }

    @Test
    fun blocksSelfClickInsideAssistantOverlayAndOwnPackage() {
        val overlayRect = UiRect(900, 1800, 1050, 1950)
        val snap = baseSnapshot(overlayBounds = listOf(overlayRect))

        val insideOverlay = gate.evaluate(
            UiAction.Tap(950, 1850, label = "Orb"),
            snap,
            ExecutionMode.ACT,
        )
        assertTrue(insideOverlay is SafetyDecision.Block)
        assertTrue((insideOverlay as SafetyDecision.Block).reason.contains("self-click", ignoreCase = true))

        val ownPkgSnap = baseSnapshot(packageName = "com.skydive.mobile")
        val ownPkgBlocked = gate.evaluate(
            UiAction.Tap(200, 200, label = "Next"),
            ownPkgSnap,
            ExecutionMode.ACT,
            allowOwnPackage = false,
        )
        assertTrue(ownPkgBlocked is SafetyDecision.Block)

        val ownPkgAllowedForTestLab = gate.evaluate(
            UiAction.Tap(200, 200, label = "Next"),
            ownPkgSnap,
            ExecutionMode.ACT,
            allowOwnPackage = true,
        )
        assertEquals(SafetyDecision.Allow, ownPkgAllowedForTestLab)
    }

    @Test
    fun blocksAllMutatingActionsInGuideMode() {
        val snap = baseSnapshot()
        val mutatingActions = listOf(
            UiAction.Tap(100, 100, label = "Next"),
            UiAction.LongPress(100, 100),
            UiAction.Swipe(100, 500, 100, 100),
            UiAction.Scroll(ScrollDirection.DOWN),
            UiAction.TypeText("hello"),
            UiAction.OpenApp("Maps"),
            UiAction.GoBack(),
            UiAction.GoHome(),
        )

        for (action in mutatingActions) {
            val decision = gate.evaluate(action, snap, ExecutionMode.GUIDE)
            assertTrue("Expected Block in GUIDE mode for $action", decision is SafetyDecision.Block)
        }

        val highlight = UiAction.GuideHighlight(UiRect(10, 10, 100, 100), "Tap Next", "Tap Next here.")
        assertEquals(SafetyDecision.Allow, gate.evaluate(highlight, snap, ExecutionMode.GUIDE))
        assertEquals(SafetyDecision.Allow, gate.evaluate(UiAction.SpeakOnly("Hi"), snap, ExecutionMode.GUIDE))
        assertEquals(SafetyDecision.Allow, gate.evaluate(UiAction.Stop(), snap, ExecutionMode.GUIDE))
    }

    @Test
    fun requiresPlainEnglishConfirmationForIrreversiblePayment() {
        val payNode = UiNode(
            id = 7,
            text = "Send $25 to Alex",
            bounds = UiRect(100, 1200, 980, 1340),
            clickable = true,
        )
        val snap = baseSnapshot(packageName = "com.example.quickpay", nodes = listOf(payNode))
        val action = UiAction.Tap(540, 1270, nodeId = 7, label = "Send $25 to Alex")

        val decision = gate.evaluate(
            action = action,
            snapshot = snap,
            mode = ExecutionMode.ACT,
            userCommand = "send $25 to alex",
        )
        assertTrue(decision is SafetyDecision.RequireConfirm)

        val request = (decision as SafetyDecision.RequireConfirm).request
        val fieldMap = request.fields.toMap()
        assertEquals(setOf("App", "Action", "Target", "Note"), fieldMap.keys)
        assertEquals("Send $25 to Alex", fieldMap["Target"])

        // Ensure zero pixel coordinates or developer enum jargon appear in plain-English fields.
        val allFieldText = request.fields.joinToString(" ") { "${it.first}: ${it.second}" }
        assertFalse(allFieldText.contains("540"))
        assertFalse(allFieldText.contains("1270"))
        assertFalse(allFieldText.contains("ExecutionMode"))
        assertFalse(allFieldText.contains("POLICY"))
    }

    @Test
    fun dualVerifierRejectsScopeWideningOrMismatchedTargets() {
        val approvedTap = UiAction.Tap(x = 540, y = 1270, nodeId = 7, label = "Send $25")
        val sameTap = UiAction.Tap(x = 540, y = 1270, nodeId = 7, label = "Send $25")
        val differentTargetTap = UiAction.Tap(x = 540, y = 1270, nodeId = 8, label = "Send $250")
        val typeText = UiAction.TypeText(text = "250", submit = true)

        assertTrue(gate.validateApprovalScope(approvedTap, sameTap))
        assertFalse(gate.validateApprovalScope(approvedTap, typeText))
        assertFalse(gate.validateApprovalScope(approvedTap, differentTargetTap))
    }
}
