package com.skydive.mobile.system

import android.accessibilityservice.AccessibilityService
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
import com.skydive.mobile.ui.SecretKeyProvider
import com.skydive.mobile.ui.overlay.OverlaySuspensionController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.InvalidKeyException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.SecretKey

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
    // 9. Adversarial Review Regression Tests (P0 + P1 Findings 1-11)
    // -------------------------------------------------------------------------

    @Test
    fun accessibilityConfigDeclaresCanTakeScreenshotAndUsesFrameworkErrorConstants() {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val appDir = if (cwd.name == "app") cwd else File(cwd, "app")
        val xmlFile = File(appDir, "src/main/res/xml/accessibility_service_config.xml")
        assertTrue("Expected accessibility_service_config.xml at ${xmlFile.absolutePath}", xmlFile.exists())
        val content = xmlFile.readText()
        assertTrue(
            "accessibility_service_config.xml MUST declare android:canTakeScreenshot=\"true\"",
            content.contains("android:canTakeScreenshot=\"true\""),
        )
        assertEquals(3, AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
        assertEquals(6, AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
    }

    @Test
    fun intentShortcutRunnerGatesPrivilegedSettingsPanelsByAppName() {
        val dispatched = mutableListOf<String>()
        val runner = IntentShortcutRunner(
            context = android.content.ContextWrapper(null),
            deepLinkDispatcher = { uriOrAction, _, _ ->
                dispatched.add(uriOrAction)
                true
            },
        )

        val privilegedPanels = listOf(
            "accessibility settings",
            "security settings",
            "privacy settings",
            "app settings",
            "location settings",
            "developer options",
            "device admin",
        )
        for (panel in privilegedPanels) {
            val unconfirmed = runner.openApp(appName = panel, deepLinkUri = null)
            assertFalse("Unconfirmed '$panel' MUST be blocked", unconfirmed.succeeded)

            val confirmedNoBio = runner.openApp(
                appName = panel,
                deepLinkUri = null,
                userConfirmed = true,
                biometricVerified = false,
            )
            assertFalse("Confirmed without biometric '$panel' MUST be blocked", confirmedNoBio.succeeded)
        }
        assertTrue("No privileged settings panel should dispatch without confirmation+biometric", dispatched.isEmpty())

        // Confirmed + biometricVerified MUST succeed for privileged settings panels.
        val approvedAccessibility = runner.openApp(
            appName = "accessibility settings",
            deepLinkUri = null,
            userConfirmed = true,
            biometricVerified = true,
        )
        assertTrue(approvedAccessibility.succeeded)
        assertEquals(1, dispatched.size)
        assertEquals("android.settings.ACCESSIBILITY_SETTINGS", dispatched.last())

        // Benign settings panels continue working without confirmation.
        for (benign in listOf("wifi settings", "battery settings", "storage settings")) {
            val res = runner.openApp(appName = benign, deepLinkUri = null)
            assertTrue("Expected benign settings '$benign' to succeed", res.succeeded)
        }
    }

    @Test
    fun configStoreFailsClosedOnEncryptionErrorRecoversViaKeyResetAndPurgesStaleCiphertext() {
        // 1. Fail-closed: if encryption throws, NEVER persist plaintext in SharedPreferences.
        val failingPrefs = InMemorySharedPreferences()
        val alwaysFailingProvider = object : SecretKeyProvider {
            override fun getOrCreateKey(): SecretKey = throw SecurityException("Keystore unavailable")
            override fun resetKey(): SecretKey = throw SecurityException("Keystore reset failed")
        }
        val failingStore = ConfigStore(prefs = failingPrefs, secretBox = SecretBox(alwaysFailingProvider))
        failingStore.apiKey = "sk-must-never-be-stored-plaintext"
        failingStore.groqApiKey = "gsk_must_never_be_stored_plaintext"
        assertNull(failingPrefs.getString(ConfigStore.KEY_API_KEY, null))
        assertNull(failingPrefs.getString(ConfigStore.KEY_GROQ_API_KEY, null))

        // 2. Recoverable key invalidation: resetKey() + single retry succeeds.
        val backingProvider = EphemeralAesKeyProvider()
        var firstKeyCall = true
        var resetCalls = 0
        val flakyKeyProvider = object : SecretKeyProvider {
            override fun getOrCreateKey(): SecretKey {
                if (firstKeyCall) {
                    firstKeyCall = false
                    throw InvalidKeyException("Simulated AndroidKeyStore invalidation")
                }
                return backingProvider.getOrCreateKey()
            }

            override fun resetKey(): SecretKey {
                resetCalls++
                return backingProvider.resetKey()
            }
        }
        val recoveringBox = SecretBox(flakyKeyProvider)
        val recoveredCipher = recoveringBox.encrypt("sk-recovered-after-reset")
        assertEquals(1, resetCalls)
        assertTrue(recoveringBox.isEncrypted(recoveredCipher))
        assertEquals("sk-recovered-after-reset", recoveringBox.decrypt(recoveredCipher))

        // 3. Permanent key invalidation on read: purges undecryptable stale ciphertext from SharedPreferences.
        val stalePrefs = InMemorySharedPreferences()
        val oldBox = SecretBox(EphemeralAesKeyProvider())
        val newBox = SecretBox(EphemeralAesKeyProvider())
        val staleCipher = oldBox.encrypt("sk-encrypted-with-old-invalidated-key")
        stalePrefs.rawPut(ConfigStore.KEY_GROQ_API_KEY, staleCipher)
        assertTrue(stalePrefs.contains(ConfigStore.KEY_GROQ_API_KEY))

        val storeWithRotatedKey = ConfigStore(prefs = stalePrefs, secretBox = newBox)
        assertEquals("", storeWithRotatedKey.groqApiKey)
        assertFalse(
            "Undecryptable stale ciphertext MUST be cleared after permanent key invalidation",
            stalePrefs.contains(ConfigStore.KEY_GROQ_API_KEY),
        )
    }

    @Test
    fun overlaySuspensionControllerRecoversFromDetachCancellationAndSerializesConcurrentSettle() = runBlocking {
        // 1. Cancellation while suspended inside onDetachForSuspend MUST NOT leak depth or leave overlay detached.
        var detaches = 0
        var reattaches = 0
        val detachEntered = CompletableDeferred<Unit>()
        val releaseDetach = CompletableDeferred<Unit>()
        val cancelController = OverlaySuspensionController(
            onDetachForSuspend = {
                detaches++
                detachEntered.complete(Unit)
                releaseDetach.await()
            },
            onReattachAfterSuspend = { reattaches++ },
            delayFn = {},
        )
        val job = launch {
            cancelController.withOverlaySuspended(settleMs = 35L) {
                "should_not_run"
            }
        }
        detachEntered.await()
        val cancelJob = launch { job.cancelAndJoin() }
        releaseDetach.complete(Unit)
        cancelJob.join()

        assertEquals(1, detaches)
        assertEquals(1, reattaches)
        assertEquals(0, cancelController.currentSuspendDepth())

        // 2. Concurrent caller entering during the 35ms settle window MUST wait the remaining settle time.
        var fakeNow = 1_000L
        val caller1InDelay = CompletableDeferred<Unit>()
        val releaseCaller1Delay = CompletableDeferred<Unit>()
        val recordedDelays = mutableListOf<Long>()
        val raceController = OverlaySuspensionController(
            onDetachForSuspend = {},
            onReattachAfterSuspend = {},
            delayFn = { ms ->
                synchronized(recordedDelays) { recordedDelays.add(ms) }
                if (ms == 35L) {
                    caller1InDelay.complete(Unit)
                    releaseCaller1Delay.await()
                }
            },
            monotonicClockMs = { fakeNow },
        )

        val c1 = async {
            raceController.withOverlaySuspended(settleMs = 35L) { "c1" }
        }
        caller1InDelay.await()
        fakeNow = 1_010L // 10ms into the 35ms settle window -> 25ms remaining!
        val c2 = async {
            raceController.withOverlaySuspended(settleMs = 35L) { "c2" }
        }
        assertEquals("c2", c2.await())
        releaseCaller1Delay.complete(Unit)
        assertEquals("c1", c1.await())

        assertEquals(listOf(35L, 25L), recordedDelays)
        assertEquals(0, raceController.currentSuspendDepth())
    }

    @Test
    fun raspShieldRecoversOnOwnPackageReturnAndRetriesFailedApplyProfile() {
        val flagBridge = FakeServiceFlagBridge()
        val overlayBridge = FakeOverlayShieldBridge()
        val secureBridge = FakeSecureSettingsBridge(granted = false, initial = AERO_COMPONENT)
        val controller = RaspShieldController(
            serviceComponentFlattened = AERO_COMPONENT,
            serviceFlagBridge = flagBridge,
            overlayBridge = overlayBridge,
            secureSettingsBridge = secureBridge,
        )

        // Enter banking app -> BANKING_SHIELDED.
        val banking = controller.onForegroundPackageChanged("com.snapwork.hdfc", isActiveSession = true)
        assertEquals(RaspShieldProfile.BANKING_SHIELDED, banking.profile)
        assertEquals(RaspShieldController.BANKING_SHIELDED_FLAGS, banking.appliedFlags)
        assertTrue(banking.overlayDetached)

        // Fail applyProfile() on first return to own package (AERO / FixtureActivity).
        flagBridge.nextReturn = false
        val failedRestore = controller.onForegroundPackageChanged("com.skydive.mobile", isActiveSession = true)
        assertFalse(failedRestore.bankingDetected)
        assertFalse(failedRestore.overlayDetached)
        assertEquals(1, overlayBridge.attachCalls)
        assertEquals(
            "appliedFlags must NOT update when applyProfile() returns false",
            RaspShieldController.BANKING_SHIELDED_FLAGS,
            failedRestore.appliedFlags,
        )
        val callsAfterFailedRestore = flagBridge.applyCalls

        // Subsequent call MUST retry applyProfile() and restore ACTIVE_FULL_FLAGS cleanly.
        flagBridge.nextReturn = true
        val retriedRestore = controller.onForegroundPackageChanged("com.skydive.mobile", isActiveSession = true)
        assertEquals(callsAfterFailedRestore + 1, flagBridge.applyCalls)
        assertEquals(RaspShieldProfile.ACTIVE_FULL, retriedRestore.profile)
        assertEquals(RaspShieldController.ACTIVE_FULL_FLAGS, retriedRestore.appliedFlags)
        assertEquals(RaspShieldController.ACTIVE_FULL_EVENT_TYPES, retriedRestore.appliedEventTypes)
    }

    @Test
    fun biometricApprovalRegistryEnforcesTtlAndPreventsDuplicateActiveTokenOverwrite() {
        val req = ConfirmRequest(
            id = "confirm_ttl_1",
            appLabel = "UPI",
            summaryTitle = "Confirm payment",
            fields = listOf("Amount" to "₹500"),
            pendingAction = UiAction.OpenApp("UPI", "upi://pay?pa=alice@upi"),
            requiresBiometric = true,
        )
        var firstApproved = 0
        var secondApproved = 0

        val t0 = 10_000L
        val token1 = BiometricApprovalRegistry.register(
            request = req,
            onApproved = { firstApproved++ },
            onDenied = {},
            nowMs = t0,
            ttlMs = BiometricApprovalRegistry.DEFAULT_TTL_MS,
        )
        // Duplicate register for same active request.id MUST NOT overwrite active token or callbacks.
        val token2 = BiometricApprovalRegistry.register(
            request = req,
            onApproved = { secondApproved++ },
            onDenied = {},
            nowMs = t0 + 5_000L,
            ttlMs = BiometricApprovalRegistry.DEFAULT_TTL_MS,
        )
        assertEquals(token1, token2)
        assertTrue(BiometricApprovalRegistry.hasActive(req.id, nowMs = t0 + 10_000L))

        // After TTL (120_000ms), entry MUST expire and reject peek/completeApproved.
        val afterExpiry = t0 + BiometricApprovalRegistry.DEFAULT_TTL_MS + 1L
        assertNull(BiometricApprovalRegistry.peek(req.id, token1, nowMs = afterExpiry))
        assertFalse(BiometricApprovalRegistry.completeApproved(req.id, token1, nowMs = afterExpiry))
        assertEquals(0, firstApproved)
        assertEquals(0, secondApproved)
        assertEquals(0, BiometricApprovalRegistry.pendingCount(nowMs = afterExpiry))

        // Cancel invalidates pending entry cleanly.
        val token3 = BiometricApprovalRegistry.register(
            request = req.copy(id = "confirm_cancel_1"),
            onApproved = { firstApproved++ },
            onDenied = {},
            nowMs = afterExpiry,
        )
        assertTrue(BiometricApprovalRegistry.cancel("confirm_cancel_1"))
        assertFalse(BiometricApprovalRegistry.completeApproved("confirm_cancel_1", token3, nowMs = afterExpiry + 10L))
        assertEquals(0, firstApproved)
    }

    @Test
    fun somAnnotatorAnnotateJpegFailsClosedWhenPiiMasksExist() {
        val fakeRawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03)
        val normalNodes = (1..6).map { i ->
            UiNode(id = i, text = "Button $i", bounds = UiRect(20, i * 120, 400, i * 120 + 60), clickable = true)
        }

        // Explicit PII redaction rect + decode failure on JVM -> MUST fail closed with empty ByteArray!
        val maskedResult = SomAnnotator.annotateJpeg(
            rawJpeg = fakeRawJpeg,
            nodes = normalNodes,
            screenWidth = 1080,
            screenHeight = 2400,
            piiRedactionRects = listOf(UiRect(10, 10, 300, 100)),
        )
        assertEquals(0, maskedResult.size)

        // Password node without explicit redaction rects -> MUST ALSO fail closed!
        val passwordNodes = normalNodes + UiNode(
            id = 99,
            text = "",
            bounds = UiRect(40, 900, 800, 980),
            editable = true,
            isPassword = true,
        )
        val passwordResult = SomAnnotator.annotateJpeg(
            rawJpeg = fakeRawJpeg,
            nodes = passwordNodes,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(0, passwordResult.size)

        // Contrast: when NO PII masks exist, decode failure falls back to rawJpeg cleanly.
        val unmaskedResult = SomAnnotator.annotateJpeg(
            rawJpeg = fakeRawJpeg,
            nodes = normalNodes,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(fakeRawJpeg.size, unmaskedResult.size)
    }

    @Test
    fun a11yReadGateMonotonicSequencePreventsStaleWorkerFromOverwritingNewerCache() = runBlocking {
        val gate = A11yReadGate<String>(maxWorkers = 4, timeoutMs = 100L)
        val staleStarted = CountDownLatch(1)
        val releaseStale = CountDownLatch(1)
        val staleFinished = CountDownLatch(1)
        try {
            // Call 1 (seq=1) wedges past timeoutMs and times out.
            val timedOut = gate.read {
                staleStarted.countDown()
                releaseStale.await(5, TimeUnit.SECONDS)
                try {
                    "stale_v1"
                } finally {
                    staleFinished.countDown()
                }
            }
            assertTrue(timedOut.timedOut)
            assertTrue(staleStarted.await(1, TimeUnit.SECONDS))

            // Call 2 (seq=2) completes quickly and populates cache with fresh_v2.
            val fresh = gate.read { "fresh_v2" }
            assertFalse(fresh.degraded)
            assertEquals("fresh_v2", fresh.value)
            assertEquals("fresh_v2", gate.cachedValue())

            // Release wedged Call 1 (seq=1) -> must NOT overwrite fresh_v2!
            releaseStale.countDown()
            assertTrue(staleFinished.await(2, TimeUnit.SECONDS))
            // Brief settle for worker to run post-readBlock updateCacheIfNewer.
            Thread.sleep(40L)

            assertEquals("fresh_v2", gate.cachedValue())
        } finally {
            releaseStale.countDown()
            gate.shutdown()
        }
    }

    @Test
    fun androidDeviceDriverPreservesPiiRedactionRectsAcrossDoubleRedactionOnDemandVisual() {
        val rawSnapshot = ScreenSnapshot(
            generation = 1L,
            timestampMs = 1000L,
            packageName = "com.example.console",
            screenWidth = 1080,
            screenHeight = 2400,
            nodes = listOf(
                UiNode(id = 1, text = "OTP is 839201", bounds = UiRect(60, 220, 900, 320)),
                UiNode(id = 2, text = "Owner: priya.sharma@acme.co.in", bounds = UiRect(60, 360, 900, 460)),
            ),
        )
        // Simulate pass 1 inside AndroidDeviceDriver.captureSnapshot().
        val firstPass = PiiRedactor().redact(rawSnapshot)
        assertEquals(2, firstPass.redactionRects.size)

        val fakeAudio = object : AudioCoordinator {
            override val isSpeakerHalfDuplex: Boolean = false
            override val micRmsFlow = kotlinx.coroutines.flow.MutableStateFlow(0f)
            override fun isHeadsetConnected(): Boolean = false
            override fun speak(text: String, onDone: (() -> Unit)?) = Unit
            override fun stopSpeaking() = Unit
            override fun startListening(onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) = Unit
            override fun finishListeningAndTranscribe() = Unit
            override fun stopListening() = Unit
            override fun release() = Unit
        }
        val driver = AndroidDeviceDriver(
            context = android.content.ContextWrapper(null),
            voiceCoordinator = fakeAudio,
        )

        // Simulate pass 2 inside captureOnDemandVisual() with no caller rects: MUST still keep all 2 PII rects!
        val (_, combinedNoCaller) = driver.resolveOnDemandRedactionRects(
            snapshot = firstPass.snapshot,
            callerRedactionRects = emptyList(),
        )
        assertEquals(firstPass.redactionRects, combinedNoCaller)

        // Extra caller rect is merged cleanly and deduplicated.
        val extraRect = UiRect(0, 500, 400, 600)
        val (_, combinedWithCaller) = driver.resolveOnDemandRedactionRects(
            snapshot = firstPass.snapshot,
            callerRedactionRects = listOf(firstPass.redactionRects.first(), extraRect),
        )
        assertEquals(3, combinedWithCaller.size)
        assertTrue(combinedWithCaller.containsAll(firstPass.redactionRects))
        assertTrue(combinedWithCaller.contains(extraRect))
    }

    // -------------------------------------------------------------------------
    // Test fakes
    // -------------------------------------------------------------------------

    private class FakeServiceFlagBridge : RaspShieldController.ServiceFlagBridge {
        var lastFlags: Int = -1
        var lastEventTypes: Int = -1
        var applyCalls: Int = 0
        var nextReturn: Boolean = true
        override fun applyProfile(flags: Int, eventTypes: Int): Boolean {
            applyCalls++
            lastFlags = flags
            lastEventTypes = eventTypes
            return nextReturn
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
