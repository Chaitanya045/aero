package com.skydive.mobile.core.router

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.ScrollDirection
import com.skydive.mobile.core.model.UiAction
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCommandRouterTest {

    private fun sampleSnapshot(): ScreenSnapshot = ScreenSnapshot(
        generation = 1L,
        timestampMs = 1000L,
        packageName = "com.example.demo",
        screenWidth = 1080,
        screenHeight = 2400,
        nodes = listOf(
            UiNode(
                id = 1,
                text = "Settings",
                bounds = UiRect(100, 200, 400, 320),
                clickable = true,
            ),
            UiNode(
                id = 2,
                contentDesc = "Search Products",
                bounds = UiRect(500, 200, 900, 320),
                clickable = true,
            ),
            UiNode(
                id = 3,
                text = "Dark Mode",
                bounds = UiRect(100, 400, 900, 520),
                checkable = true,
                checked = false,
            ),
            UiNode(
                id = 4,
                text = "Static Banner",
                bounds = UiRect(100, 600, 900, 720),
                clickable = false,
            ),
        ),
    )

    @Test
    fun routesHardStopCaseInsensitively() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        for (cmd in listOf("stop", "CANCEL", "Halt", "abort")) {
            val match = router.route(cmd, snap)
            assertNotNull("Expected match for $cmd", match)
            assertTrue(match!!.action is UiAction.Stop)
        }
    }

    @Test
    fun routesNavigationBackAndHome() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val back = router.route("Go Back", snap)
        assertNotNull(back)
        assertTrue(back!!.action is UiAction.GoBack)

        val home = router.route("home screen", snap)
        assertNotNull(home)
        assertTrue(home!!.action is UiAction.GoHome)
    }

    @Test
    fun routesScrollAndRemembersDirectionForALittleMore() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val up = router.route("Scroll up", snap)
        assertNotNull(up)
        val upAction = up!!.action as UiAction.Scroll
        assertEquals(ScrollDirection.UP, upAction.direction)
        assertEquals(0.55f, upAction.amountFraction, 0.001f)

        val more = router.route("a little more", snap)
        assertNotNull(more)
        val moreAction = more!!.action as UiAction.Scroll
        assertEquals(ScrollDirection.UP, moreAction.direction)
        assertEquals(0.35f, moreAction.amountFraction, 0.001f)

        val left = router.route("scroll left", snap)
        assertEquals(ScrollDirection.LEFT, (left!!.action as UiAction.Scroll).direction)
        val moreLeft = router.route("a little more", snap)
        assertEquals(ScrollDirection.LEFT, (moreLeft!!.action as UiAction.Scroll).direction)
    }

    @Test
    fun routesOpenAppAndAndroidIntentShortcuts() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val mapsSearch = router.route("open maps coffee", snap)
        assertNotNull(mapsSearch)
        val mapsAction = mapsSearch!!.action as UiAction.OpenApp
        assertEquals("Maps", mapsAction.appName)
        assertEquals("geo:0,0?q=coffee", mapsAction.deepLinkUri)

        val displaySettings = router.route("Open Display Settings", snap)
        assertNotNull(displaySettings)
        val settingsAction = displaySettings!!.action as UiAction.OpenApp
        assertEquals("android.settings.DISPLAY_SETTINGS", settingsAction.deepLinkUri)

        val genericApp = router.route("open Spotify", snap)
        assertNotNull(genericApp)
        val spotifyAction = genericApp!!.action as UiAction.OpenApp
        assertEquals("Spotify", spotifyAction.appName)
        assertNull(spotifyAction.deepLinkUri)
    }

    @Test
    fun routesTapByLabelAndNodeId() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val tapLabel = router.route("tap settings", snap)
        assertNotNull(tapLabel)
        val tapAction = tapLabel!!.action as UiAction.Tap
        assertEquals(1, tapAction.nodeId)
        assertEquals(250, tapAction.x)
        assertEquals(260, tapAction.y)
        assertEquals("Settings", tapAction.label)
        assertEquals(UiRect(100, 200, 400, 320), tapLabel.matchedNodeBounds)

        val tapCheckable = router.route("click dark mode", snap)
        assertNotNull(tapCheckable)
        assertEquals(3, (tapCheckable!!.action as UiAction.Tap).nodeId)

        val tapById = router.route("tap 2", snap)
        assertNotNull(tapById)
        assertEquals(2, (tapById!!.action as UiAction.Tap).nodeId)

        // Non-clickable label should not match local tap and should escalate.
        assertNull(router.route("tap static banner", snap))
    }

    @Test
    fun routesGuideHighlightShortcutAndTypeText() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val guide = router.route("show me dark mode", snap)
        assertNotNull(guide)
        val highlight = guide!!.action as UiAction.GuideHighlight
        assertEquals(UiRect(100, 400, 900, 520), highlight.bounds)
        assertEquals("Tap Dark Mode", highlight.label)
        assertEquals("Tap Dark Mode here.", highlight.spokenHint)

        val typed = router.route("type Hello World", snap)
        assertNotNull(typed)
        assertEquals("Hello World", (typed!!.action as UiAction.TypeText).text)
    }

    @Test
    fun escalatesComplexFinancialAndMessagingCommandsToCloud() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        assertNull(router.route("send $25 to alex", snap))
        assertNull(router.route("pay bob $10 for lunch", snap))
        assertNull(router.route("find the cheapest flight to tokyo", snap))
        assertNull(router.route("open maps and then send $25 to alex", snap))
    }

    @Test
    fun routesSingleStepToggleWhenMatchingInteractiveNodeIsVisible() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val toggle = router.route("toggle dark mode", snap)
        assertNotNull(toggle)
        val toggleAction = toggle!!.action as UiAction.Tap
        assertEquals(3, toggleAction.nodeId)
        assertEquals("Dark Mode", toggleAction.label)
        assertEquals("LOCAL_TOGGLE", toggle.routeLabel)

        val turnOff = router.route("turn off dark mode", snap)
        assertNotNull(turnOff)
        assertEquals(3, (turnOff!!.action as UiAction.Tap).nodeId)

        val turnOn = router.route("turn on dark mode", snap)
        assertNotNull(turnOn)
        assertEquals(3, (turnOn!!.action as UiAction.Tap).nodeId)

        // When no matching toggle node is visible on screen, escalate to multi-step cloud loop.
        assertNull(router.route("turn off wifi", snap))
        assertNull(router.route("toggle bluetooth", snap))
    }

    @Test
    fun escalatesCompoundAndMultiClauseCommandsToMultiStepLoop() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        assertNull(router.route("Turn off Dark Mode and tap Settings", snap))
        assertNull(router.route("Turn off Dark Theme and tap Open Maps", snap))
        assertNull(router.route("Open YouTube and search lo-fi beats", snap))
        assertNull(router.route("Open YouTube search lo-fi beats", snap))
        assertNull(router.route("Open Spotify play chill beats", snap))
        assertNull(router.route("Open Settings, turn off Wi-Fi", snap))
        assertNull(router.route("Open Maps & find coffee", snap))
        assertNull(router.route("Open Settings then toggle Dark Mode", snap))
        assertNull(router.route("Tap Settings after scrolling down", snap))
        assertNull(router.route("Scroll down and tap Settings", snap))
        assertNull(router.route("Open WhatsApp message Alex", snap))
    }

    @Test
    fun normalizesTrailingSentencePunctuationAndNaturalCommasOnTierZero() {
        val router = LocalCommandRouter()
        val snap = sampleSnapshot()

        val stop = router.route("Stop.", snap)
        assertNotNull(stop)
        assertTrue(stop!!.action is UiAction.Stop)

        val cancel = router.route("Cancel!", snap)
        assertNotNull(cancel)
        assertTrue(cancel!!.action is UiAction.Stop)

        val back = router.route("Go back.", snap)
        assertNotNull(back)
        assertTrue(back!!.action is UiAction.GoBack)

        val scrollDot = router.route("Scroll down.", snap)
        assertNotNull(scrollDot)
        assertEquals(ScrollDirection.DOWN, (scrollDot!!.action as UiAction.Scroll).direction)

        val scrollPlease = router.route("Scroll down, please", snap)
        assertNotNull(scrollPlease)
        assertEquals(ScrollDirection.DOWN, (scrollPlease!!.action as UiAction.Scroll).direction)

        val openSettings = router.route("Open settings.", snap)
        assertNotNull(openSettings)
        assertEquals("android.settings.SETTINGS", (openSettings!!.action as UiAction.OpenApp).deepLinkUri)

        val typeWithComma = router.route("Type hello, world", snap)
        assertNotNull(typeWithComma)
        assertEquals("hello, world", (typeWithComma!!.action as UiAction.TypeText).text)
    }
}
