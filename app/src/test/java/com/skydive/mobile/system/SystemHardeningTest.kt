package com.skydive.mobile.system

import android.content.SharedPreferences
import com.skydive.mobile.core.model.ConfirmRequest
import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.safety.PiiRedactor
import com.skydive.mobile.ui.BiometricApprovalRegistry
import com.skydive.mobile.ui.ConfigStore
import com.skydive.mobile.ui.EphemeralAesKeyProvider
import com.skydive.mobile.ui.SecretBox
import com.skydive.mobile.ui.overlay.OverlaySuspensionController
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SystemHardeningTest {

    @After
    fun tearDown() {
        BiometricApprovalRegistry.clearAll()
    }

    // -------------------------------------------------------------------------
    // 1. A11yReadGate anti-wedge bounded daemon executor
    // -------------------------------------------------------------------------

    @Test
    fun a11yReadGateRecoversFromWedgedBinderWithCachedDegradedSnapshotAt1500ms() = runBlocking {
        val gate = A11yReadGate<String>(maxWorkers = 8, timeoutMs = A11yReadGate.DEFAULT_TIMEOUT_MS)
        val releaseWedge = CountDownLatch(1)
        try {
            val initial = gate.read { "healthy_tree_v1" }
            assertFalse(initial.degraded)
            assertFalse(initial.fromCache)
            assertEquals("healthy_tree_v1", initial.value)

            val startedMs = System.currentTimeMillis()
            val wedged = gate.read {
                releaseWedge.await(15, TimeUnit.SECONDS)
                "should_never_arrive_in_time"
            }
            val elapsedMs = System.currentTimeMillis() - startedMs

            assertTrue("Expected degraded=true on wedged binder", wedged.degraded)
            assertTrue("Expected fromCache=true", wedged.fromCache)
            assertTrue("Expected timedOut=true", wedged.timedOut)
            assertEquals("healthy_tree_v1", wedged.value)
            assertTrue("Expected timeout near 1500ms (got ${elapsedMs}ms)", elapsedMs in 1350L..2500L)
            assertEquals(1L, gate.metrics().timeouts)
            assertEquals(1L, gate.metrics().cacheFallbacks)
        } finally {
            releaseWedge.countDown()
            gate.shutdown()
        }
    }

    @Test
    fun a11yReadGateCoalescesSingleFlightAndEnforcesMaxWorkersCeiling() = runBlocking {
        val gate = A11yReadGate<String>(maxWorkers = 2, timeoutMs = 180L)
        val execCount = AtomicInteger(0)
        val latch1 = CountDownLatch(1)
        val latch2 = CountDownLatch(1)
        val started1 = CountDownLatch(1)
        val started2 = CountDownLatch(1)
        try {
            // Single-flight: 4 concurrent callers share 1 execution.
            val results = (1..4).map {
                async {
                    gate.read {
                        execCount.incrementAndGet()
                        Thread.sleep(60L)
                        "coalesced_snapshot"
                    }
                }
            }.awaitAll()
            assertEquals(1, execCount.get())
            assertTrue(results.all { !it.degraded && it.value == "coalesced_snapshot" })

            // Wedge both worker slots (maxWorkers = 2).
            val w1 = gate.read {
                started1.countDown()
                latch1.await(10, TimeUnit.SECONDS)
                "w1"
            }
            assertTrue(w1.timedOut)
            assertTrue(started1.await(1, TimeUnit.SECONDS))

            val w2 = gate.read {
                started2.countDown()
                latch2.await(10, TimeUnit.SECONDS)
                "w2"
            }
            assertTrue(w2.timedOut)
            assertTrue(started2.await(1, TimeUnit.SECONDS))

            // Third read must fail fast with poolExhausted=true without blocking 180ms or spawning thread #3.
            val t0 = System.currentTimeMillis()
            val exhausted = gate.read { "w3" }
            val fastElapsed = System.currentTimeMillis() - t0
            assertTrue(exhausted.degraded)
            assertTrue(exhausted.poolExhausted)
            assertTrue(exhausted.fromCache)
            assertEquals("coalesced_snapshot", exhausted.value)
            assertTrue("Expected fail-fast pool rejection (<100ms), got ${fastElapsed}ms", fastElapsed < 100L)
            assertEquals(1L, gate.metrics().poolRejections)
        } finally {
            latch1.countDown()
            latch2.countDown()
            gate.shutdown()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Two-Tier RaspShieldController (NP06 invariant) & AccessibilityListCodec
    // -------------------------------------------------------------------------

    @Test
    fun raspShieldTierANeverCallsComponentDisableWithoutWriteSecureSettings() {
        val flagBridge = FakeServiceFlagBridge()
        val overlayBridge = FakeOverlayShieldBridge()
        val secureBridge = FakeSecureSettingsBridge(granted = false, initial = AERO_COMPONENT)
        val componentBridge = FakeComponentStateBridge()

        val controller = RaspShieldController(
            serviceComponentFlattened = AERO_COMPONENT,
            serviceFlagBridge = flagBridge,
            overlayBridge = overlayBridge,
            secureSettingsBridge = secureBridge,
            componentStateBridge = componentBridge,
            tierBOptIn = true, // Even if opted in, WRITE_SECURE_SETTINGS is NOT granted -> MUST stay Tier A!
        )

        // Active on normal app -> full flags.
        val activeState = controller.onForegroundPackageChanged("com.google.android.youtube", isActiveSession = true)
        assertEquals(RaspShieldTier.TIER_A_DYNAMIC_FLAGS, activeState.tier)
        assertEquals(RaspShieldProfile.ACTIVE_FULL, activeState.profile)
        assertEquals(RaspShieldController.ACTIVE_FULL_FLAGS, activeState.appliedFlags)
        assertFalse(activeState.overlayDetached)

        // False positive check: powerbank must NOT trigger banking shield.
        val powerbankState = controller.onForegroundPackageChanged("com.anker.powerbank", isActiveSession = true)
        assertFalse(powerbankState.bankingDetected)
        assertFalse(powerbankState.overlayDetached)

        // Enter banking app -> strips flags + detaches overlay, NEVER calls component disable!
        val bankingState = controller.onForegroundPackageChanged("com.snapwork.hdfc", isActiveSession = true)
        assertEquals(RaspShieldTier.TIER_A_DYNAMIC_FLAGS, bankingState.tier)
        assertEquals(RaspShieldProfile.BANKING_SHIELDED, bankingState.profile)
        assertTrue(bankingState.bankingDetected)
        assertTrue(bankingState.overlayDetached)
        assertEquals(RaspShieldController.BANKING_SHIELDED_FLAGS, bankingState.appliedFlags)
        assertEquals(RaspShieldController.MINIMAL_EVENT_TYPES, bankingState.appliedEventTypes)
        assertEquals(1, overlayBridge.detachCalls)
        assertEquals(0, componentBridge.disableCalls)
        assertEquals(0, secureBridge.writeCalls)

        // Explicit NP06 guard: component disable MUST be rejected without WRITE_SECURE_SETTINGS.
        assertFalse(controller.requestComponentDisableIfAuthorized())
        assertEquals(0, componentBridge.disableCalls)

        // Leave banking app while idle -> re-attaches overlay, keeps minimal idle flags.
        val idleState = controller.onForegroundPackageChanged("com.android.launcher3", isActiveSession = false)
        assertFalse(idleState.bankingDetected)
        assertFalse(idleState.overlayDetached)
        assertEquals(RaspShieldProfile.IDLE_MINIMAL, idleState.profile)
        assertEquals(RaspShieldController.IDLE_MINIMAL_FLAGS, idleState.appliedFlags)
        assertEquals(1, overlayBridge.attachCalls)
    }

    @Test
    fun accessibilityListCodecPreservesTalkBackAndSwitchAccessOnTierB() {
        val talkBack = "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"
        val switchAccess = "com.google.android.accessibility.switchaccess/com.android.switchaccess.SwitchAccessService"
        val aeroShort = "com.skydive.mobile/.system.SkydiveAccessibilityService"
        val initial = "$talkBack:$aeroShort:$switchAccess"

        val removed = AccessibilityListCodec.removeService(initial, AERO_COMPONENT)
        assertEquals("$talkBack:$switchAccess", removed)
        assertFalse(AccessibilityListCodec.containsService(removed, AERO_COMPONENT))
        assertTrue(AccessibilityListCodec.containsService(removed, talkBack))
        assertTrue(AccessibilityListCodec.containsService(removed, switchAccess))

        val restored = AccessibilityListCodec.addService(removed, AERO_COMPONENT)
        assertEquals("$talkBack:$switchAccess:$AERO_COMPONENT", restored)
        // Idempotent add must not duplicate.
        assertEquals(restored, AccessibilityListCodec.addService(restored, aeroShort))

        // Full Tier B lifecycle test with WRITE_SECURE_SETTINGS granted.
        val secureBridge = FakeSecureSettingsBridge(granted = true, initial = initial)
        val controller = RaspShieldController(
            serviceComponentFlattened = AERO_COMPONENT,
            serviceFlagBridge = FakeServiceFlagBridge(),
            overlayBridge = FakeOverlayShieldBridge(),
            secureSettingsBridge = secureBridge,
            tierBOptIn = true,
        )

        val shielded = controller.onForegroundPackageChanged("com.phonepe.app", isActiveSession = true)
        assertEquals(RaspShieldTier.TIER_B_SECURE_SETTINGS, shielded.tier)
        assertTrue(shielded.tierBServiceRemoved)
        assertEquals("$talkBack:$switchAccess", secureBridge.storedValue)

        val unshielded = controller.onForegroundPackageChanged("com.google.android.apps.maps", isActiveSession = true)
        assertFalse(unshielded.tierBServiceRemoved)
        assertTrue(AccessibilityListCodec.containsService(secureBridge.storedValue, talkBack))
        assertTrue(AccessibilityListCodec.containsService(secureBridge.storedValue, switchAccess))
        assertTrue(AccessibilityListCodec.containsService(secureBridge.storedValue, AERO_COMPONENT))
    }

    // -------------------------------------------------------------------------
    // 3. BiometricApprovalRegistry trampoline verification
    // -------------------------------------------------------------------------

    @Test
    fun biometricApprovalRegistryEnforcesTokenSingleUseAndDenialCleanup() {
        val req = ConfirmRequest(
            id = "confirm_pay_1",
            appLabel = "UPI",
            summaryTitle = "Confirm payment",
            fields = listOf("Amount" to "₹500"),
            pendingAction = UiAction.OpenApp("UPI", "upi://pay?pa=alice@upi"),
            requiresBiometric = true,
        )
        var approved = 0
        var denied = 0
        val token = BiometricApprovalRegistry.register(
            request = req,
            onApproved = { approved++ },
            onDenied = { denied++ },
        )

        // Spoofed/wrong token must NEVER approve.
        assertFalse(BiometricApprovalRegistry.completeApproved(req.id, "forged-token"))
        assertEquals(0, approved)
        assertEquals(1, BiometricApprovalRegistry.pendingCount())

        // Valid token approves exactly once; replay is rejected.
        assertTrue(BiometricApprovalRegistry.completeApproved(req.id, token))
        assertEquals(1, approved)
        assertEquals(0, BiometricApprovalRegistry.pendingCount())
        assertFalse(BiometricApprovalRegistry.completeApproved(req.id, token))
        assertEquals(1, approved)

        // Denial cleanup path.
        val token2 = BiometricApprovalRegistry.register(
            request = req.copy(id = "confirm_pay_2"),
            onApproved = { approved++ },
            onDenied = { denied++ },
        )
        assertTrue(BiometricApprovalRegistry.completeDenied("confirm_pay_2", token2))
        assertEquals(1, denied)
        assertEquals(0, BiometricApprovalRegistry.pendingCount())
    }

    // -------------------------------------------------------------------------
    // 4. Atomic OverlaySuspensionController reference counting & finally safety
    // -------------------------------------------------------------------------

    @Test
    fun overlaySuspensionControllerRefCountsNestedCallsAndReattachesOnException() = runBlocking {
        var detaches = 0
        var reattaches = 0
        val delays = mutableListOf<Long>()
        val controller = OverlaySuspensionController(
            onDetachForSuspend = { detaches++ },
            onReattachAfterSuspend = { reattaches++ },
            delayFn = { ms -> delays.add(ms) },
        )

        val nestedResult = controller.withOverlaySuspended(settleMs = 35L) {
            assertEquals(1, detaches)
            assertEquals(0, reattaches)
            assertEquals(1, controller.currentSuspendDepth())
            controller.withOverlaySuspended(settleMs = 35L) {
                assertEquals(1, detaches)
                assertEquals(2, controller.currentSuspendDepth())
                "ok"
            }.also {
                assertEquals(1, controller.currentSuspendDepth())
                assertEquals(0, reattaches)
            }
        }
        assertEquals("ok", nestedResult)
        assertEquals(1, detaches)
        assertEquals(1, reattaches)
        assertEquals(0, controller.currentSuspendDepth())
        assertEquals(listOf(35L), delays)

        // Exception inside block MUST still re-attach cleanly in finally.
        val failed = runCatching {
            controller.withOverlaySuspended(settleMs = 35L) {
                throw IllegalStateException("gesture failed")
            }
        }
        assertTrue(failed.isFailure)
        assertEquals(2, detaches)
        assertEquals(2, reattaches)
        assertEquals(0, controller.currentSuspendDepth())
    }

    // -------------------------------------------------------------------------
    // 5. IntentShortcutRunner confirmed deep-link passthrough + strict regex
    // -------------------------------------------------------------------------

    @Test
    fun intentShortcutRunnerAllowsConfirmedSensitiveLinksAndRejectsInjections() {
        // Unconfirmed sensitive schemes MUST be blocked.
        assertFalse(IntentShortcutRunner.isSafeDeepLink("upi://pay?pa=merchant@upi&am=100"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("tel:+15551234567"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("sms:+15551234567"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("mailto:ops@example.com"))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("android.settings.ACCESSIBILITY_SETTINGS"))

        // Confirmed tel/sms/mailto succeed after SafetyGate approval.
        assertTrue(IntentShortcutRunner.isSafeDeepLink("tel:+15551234567", userConfirmed = true))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("sms:+15551234567", userConfirmed = true))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("mailto:ops@example.com", userConfirmed = true))

        // UPI & privileged Android settings require BOTH userConfirmed AND biometricVerified.
        assertFalse(IntentShortcutRunner.isSafeDeepLink("upi://pay?pa=merchant@upi&am=100", userConfirmed = true, biometricVerified = false))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("upi://pay?pa=merchant@upi&am=100", userConfirmed = true, biometricVerified = true))
        assertFalse(IntentShortcutRunner.isSafeDeepLink("android.settings.ACCESSIBILITY_SETTINGS", userConfirmed = true, biometricVerified = false))
        assertTrue(IntentShortcutRunner.isSafeDeepLink("android.settings.ACCESSIBILITY_SETTINGS", userConfirmed = true, biometricVerified = true))

        // Strict ^android\.settings\.[A-Z0-9_]+$ and injection defense ALWAYS reject even if confirmed+biometric!
        val alwaysBlocked = listOf(
            "android.settings.WIFI_SETTINGS;reboot",
            "android.settings.action.MANAGE_OVERLAY_PERMISSION",
            "android.settings.wifi_settings",
            "https://example.com /evil",
            "https://example.com\nX-Inject: 1",
            "https://example.com\u0000",
            "upi://pay?pa=alice@upi;reboot",
            "tel:911;reboot",
            "intent:#Intent;scheme=tel;end",
            "javascript:alert(1)",
            "file:///etc/passwd",
            "content://settings/secure",
        )
        for (bad in alwaysBlocked) {
            assertFalse(
                "Expected '$bad' to be blocked even when confirmed+biometric",
                IntentShortcutRunner.isSafeDeepLink(bad, userConfirmed = true, biometricVerified = true),
            )
        }

        // End-to-end IntentShortcutRunner.openApp dispatch check with stub dispatcher.
        val dispatched = mutableListOf<Triple<String, Boolean, String?>>()
        val runner = IntentShortcutRunner(
            context = android.content.ContextWrapper(null),
            deepLinkDispatcher = { uri, isSettings, pkg ->
                dispatched.add(Triple(uri, isSettings, pkg))
                true
            },
        )
        val unconfirmedUpi = runner.openApp("UPI", "upi://pay?pa=alice@upi&am=100")
        assertFalse(unconfirmedUpi.succeeded)
        assertTrue(dispatched.isEmpty())

        val confirmedUpi = runner.openApp(
            appName = "UPI",
            deepLinkUri = "upi://pay?pa=alice@upi&am=100",
            userConfirmed = true,
            biometricVerified = true,
        )
        assertTrue(confirmedUpi.succeeded)
        assertEquals(1, dispatched.size)
        assertEquals("upi://pay?pa=alice@upi&am=100", dispatched[0].first)
        assertFalse(dispatched[0].second)

        val rebootAttempt = runner.openApp(
            appName = "Settings",
            deepLinkUri = "android.settings.WIFI_SETTINGS;reboot",
            userConfirmed = true,
            biometricVerified = true,
        )
        assertFalse(rebootAttempt.succeeded)
        assertEquals(1, dispatched.size)
    }

    // -------------------------------------------------------------------------
    // 6. SomAnnotator selective SoM (4..45), 540px resize, >=8px PII mask geometry
    // -------------------------------------------------------------------------

    @Test
    fun somAnnotatorEnforcesSelectiveThreshold540pxResizeAndPiiMasks() {
        assertFalse(SomAnnotator.shouldDrawSom(0))
        assertFalse(SomAnnotator.shouldDrawSom(3))
        assertTrue(SomAnnotator.shouldDrawSom(4))
        assertTrue(SomAnnotator.shouldDrawSom(22))
        assertTrue(SomAnnotator.shouldDrawSom(45))
        assertFalse(SomAnnotator.shouldDrawSom(46))

        val nodes10 = (1..10).map { i ->
            UiNode(
                id = i,
                text = if (i == 5) "OTP is 839201" else "Btn $i",
                bounds = UiRect(100, i * 150, 900, i * 150 + 80),
                clickable = true,
                isPassword = (i == 9),
            )
        }
        val snap = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.app",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = nodes10,
        )
        val redacted = PiiRedactor().redact(snap)
        val plan = SomAnnotator.buildSinglePassPlan(
            sourceWidth = 1080,
            sourceHeight = 2400,
            nodes = redacted.snapshot.nodes,
            screenWidth = 1080,
            screenHeight = 2400,
            piiRedactionRects = redacted.redactionRects,
        )

        assertEquals(540, plan.outputWidth)
        assertEquals(1200, plan.outputHeight)
        assertTrue(plan.drawSom)
        assertEquals(10, plan.somNodes.size)
        assertEquals(2, plan.piiMaskRectsScaled.size) // OTP node (#5) + password node (#9)

        // Verify scaled OTP mask strictly covers the downscaled node rect (including >=8px padding).
        val otpScaledLeft = (100 * 0.5f).toInt()
        val otpScaledTop = (750 * 0.5f).toInt()
        val otpScaledRight = (900 * 0.5f).toInt()
        val otpScaledBottom = (830 * 0.5f).toInt()
        val otpMask = plan.piiMaskRectsScaled.first()
        assertTrue(otpMask.left < otpScaledLeft)
        assertTrue(otpMask.top < otpScaledTop)
        assertTrue(otpMask.right > otpScaledRight)
        assertTrue(otpMask.bottom > otpScaledBottom)

        // Too sparse (<4) disables SoM while keeping PII masks intact!
        val sparsePlan = SomAnnotator.buildSinglePassPlan(
            sourceWidth = 1080,
            sourceHeight = 2400,
            nodes = nodes10.take(3),
            screenWidth = 1080,
            screenHeight = 2400,
            piiRedactionRects = listOf(UiRect(92, 142, 908, 238)),
        )
        assertFalse(sparsePlan.drawSom)
        assertTrue(sparsePlan.somNodes.isEmpty())
        assertEquals(1, sparsePlan.piiMaskRectsScaled.size)

        // Too dense (>45) disables SoM box soup.
        val dense50 = (1..50).map { i ->
            UiNode(id = i, text = "Item $i", bounds = UiRect(20, i * 40, 400, i * 40 + 30), clickable = true)
        }
        val densePlan = SomAnnotator.buildSinglePassPlan(1080, 2400, dense50, 1080, 2400)
        assertFalse(densePlan.drawSom)
        assertTrue(densePlan.somNodes.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 7. Blackout Detector (<3%), Monotonic Throttle (>=410ms), SmartScrollPlanner (22%..78%)
    // -------------------------------------------------------------------------

    @Test
    fun blackoutDetectorThrottleAndSmartScrollPlannerWorkDeterministically() {
        // Blackout < 3% non-black pixels -> true; 5% -> false.
        val blackSamples = IntArray(100) { if (it < 2) 200 else 0 } // 2%
        val visibleSamples = IntArray(100) { if (it < 10) 180 else 0 } // 10%
        assertTrue(ScreenBlackoutDetector.analyzeCenterLumas(blackSamples).isBlackout)
        assertFalse(ScreenBlackoutDetector.analyzeCenterLumas(visibleSamples).isBlackout)

        // Monotonic >=410ms screenshot throttle.
        var monoClock = 10_000L
        val throttle = MonotonicScreenshotThrottle(410L) { monoClock }
        assertEquals(0L, throttle.tryAcquireNow())
        monoClock += 200L
        assertEquals(210L, throttle.tryAcquireNow())
        monoClock += 210L
        assertEquals(0L, throttle.tryAcquireNow())

        // SmartScrollPlanner picks axis-matched container and constrains to 22%..78%.
        val verticalFeed = UiNode(
            id = 10,
            className = "androidx.recyclerview.widget.RecyclerView",
            bounds = UiRect(0, 200, 1080, 2200),
            scrollable = true,
        )
        val horizontalCarousel = UiNode(
            id = 11,
            className = "android.widget.HorizontalScrollView",
            bounds = UiRect(0, 300, 1080, 700),
            scrollable = true,
        )
        val downSwipe = SmartScrollPlanner.planSwipe(
            nodes = listOf(horizontalCarousel, verticalFeed),
            direction = ScrollDirection.DOWN,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(10, downSwipe.containerNodeId)
        assertTrue(downSwipe.startY > downSwipe.endY)
        assertTrue(downSwipe.endY >= (200 + 2000 * 0.22f).toInt() - 1)
        assertTrue(downSwipe.startY <= (200 + 2000 * 0.78f).toInt() + 1)

        val rightSwipe = SmartScrollPlanner.planSwipe(
            nodes = listOf(horizontalCarousel, verticalFeed),
            direction = ScrollDirection.RIGHT,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(11, rightSwipe.containerNodeId)
        assertTrue(rightSwipe.startX > rightSwipe.endX)
        assertTrue(rightSwipe.endX >= (1080 * 0.22f).toInt() - 1)
        assertTrue(rightSwipe.startX <= (1080 * 0.78f).toInt() + 1)
    }

    // -------------------------------------------------------------------------
    // 8. ConfigStore AES-256-GCM SecretBox encryption + one-time plaintext migration
    // -------------------------------------------------------------------------

    @Test
    fun configStoreEncryptsSecretsWithAesGcmAndMigratesLegacyPlaintext() {
        val prefs = InMemorySharedPreferences()
        val secretBox = SecretBox(EphemeralAesKeyProvider())

        // Fresh IV per write + tamper detection.
        val enc1 = secretBox.encrypt("sk-live-secret-9999")
        val enc2 = secretBox.encrypt("sk-live-secret-9999")
        assertTrue(secretBox.isEncrypted(enc1))
        assertNotEquals("Fresh random IV must produce distinct ciphertexts", enc1, enc2)
        assertEquals("sk-live-secret-9999", secretBox.decrypt(enc1))
        assertEquals("sk-live-secret-9999", secretBox.decrypt(enc2))

        // Tamper 1 char in ciphertext -> GCM auth tag MUST reject!
        val tampered = enc1.dropLast(2) + if (enc1.endsWith("AA")) "BB" else "AA"
        assertNull(secretBox.decrypt(tampered))

        // Seed legacy plaintext secrets into SharedPreferences to test automatic one-time migration.
        prefs.rawPut(ConfigStore.KEY_API_KEY, "sk-legacy-plaintext-key")
        prefs.rawPut(ConfigStore.KEY_GROQ_API_KEY, "gsk_legacy_plaintext_groq")

        val store = ConfigStore(prefs = prefs, secretBox = secretBox)
        assertEquals("sk-legacy-plaintext-key", store.apiKey)
        assertEquals("gsk_legacy_plaintext_groq", store.groqApiKey)
        assertTrue(store.hasUserApiKeyOverride)

        // Raw SharedPreferences values MUST now be encrypted v1:gcm:... with zero plaintext leakage!
        val rawApi = prefs.getString(ConfigStore.KEY_API_KEY, null)
        val rawGroq = prefs.getString(ConfigStore.KEY_GROQ_API_KEY, null)
        assertNotNull(rawApi)
        assertNotNull(rawGroq)
        assertTrue(rawApi!!.startsWith(SecretBox.PREFIX_V1_GCM))
        assertTrue(rawGroq!!.startsWith(SecretBox.PREFIX_V1_GCM))
        assertFalse(rawApi.contains("sk-legacy-plaintext-key"))
        assertFalse(rawGroq.contains("gsk_legacy_plaintext_groq"))

        // Writing new values persists encrypted ciphertext and round-trips cleanly.
        store.apiKey = "sk-new-rotated-key-42"
        assertFalse(prefs.getString(ConfigStore.KEY_API_KEY, "")!!.contains("sk-new-rotated-key-42"))
        assertEquals("sk-new-rotated-key-42", store.apiKey)
    }

    // -------------------------------------------------------------------------
    // Test fakes
    // -------------------------------------------------------------------------

    private class FakeServiceFlagBridge : RaspShieldController.ServiceFlagBridge {
        var lastFlags: Int = -1
        var lastEventTypes: Int = -1
        var applyCalls: Int = 0
        override fun applyProfile(flags: Int, eventTypes: Int): Boolean {
            applyCalls++
            lastFlags = flags
            lastEventTypes = eventTypes
            return true
        }
    }

    private class FakeOverlayShieldBridge : RaspShieldController.OverlayShieldBridge {
        var detachCalls: Int = 0
        var attachCalls: Int = 0
        override fun detachOverlay() { detachCalls++ }
        override fun attachOverlay() { attachCalls++ }
    }

    private class FakeSecureSettingsBridge(
        private val granted: Boolean,
        initial: String,
    ) : RaspShieldController.SecureSettingsBridge {
        var storedValue: String = initial
        var writeCalls: Int = 0
        override fun hasWriteSecureSettings(): Boolean = granted
        override fun readEnabledServices(): String = storedValue
        override fun writeEnabledServices(value: String): Boolean {
            if (!granted) return false
            writeCalls++
            storedValue = value
            return true
        }
    }

    private class FakeComponentStateBridge : RaspShieldController.ComponentStateBridge {
        var disableCalls: Int = 0
        override fun setComponentEnabled(enabled: Boolean): Boolean {
            if (!enabled) disableCalls++
            return true
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        fun rawPut(key: String, value: String) {
            map[key] = value
        }

        override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                pending.forEach { (k, v) ->
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    companion object {
        private const val AERO_COMPONENT = "com.skydive.mobile/com.skydive.mobile.system.SkydiveAccessibilityService"
    }
}
