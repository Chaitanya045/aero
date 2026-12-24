package com.skydive.mobile.ui

import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsControllerCompat
import com.skydive.mobile.ui.components.AeroIcons
import com.skydive.mobile.ui.components.AeroNeoPopButton
import com.skydive.mobile.ui.components.NeoPopVariant
import com.skydive.mobile.ui.theme.AeroColors
import com.skydive.mobile.ui.theme.AeroRadius
import com.skydive.mobile.ui.theme.AeroSpace
import com.skydive.mobile.ui.theme.AeroTheme
import com.skydive.mobile.ui.theme.AeroType

/**
 * Deterministic on-device Test Lab activity with full Jetpack Compose accessibility semantics
 * for verifying Act Mode, Guide Mode, Multi-Step workflows, Confirmation Gate, Scrolling,
 * and real Android FLAG_SECURE blackout / auto-pause.
 */
class FixtureActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )

        setContent {
            AeroTheme {
                var darkThemeEnabled by rememberSaveable { mutableStateOf(true) }
                var secureModeEnabled by rememberSaveable { mutableStateOf(false) }
                var mapsTapCount by rememberSaveable { mutableIntStateOf(0) }
                var transferTapCount by rememberSaveable { mutableIntStateOf(0) }
                var stepsTriggered by rememberSaveable { mutableIntStateOf(0) }
                var statusMessage by rememberSaveable {
                    mutableStateOf("Ready — tap any control or test AERO commands here.")
                }

                // Sync real Android FLAG_SECURE and system bar icon luminance.
                SideEffect {
                    if (secureModeEnabled) {
                        window.setFlags(
                            WindowManager.LayoutParams.FLAG_SECURE,
                            WindowManager.LayoutParams.FLAG_SECURE,
                        )
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !darkThemeEnabled
                        isAppearanceLightNavigationBars = !darkThemeEnabled
                    }
                }

                TestLabScreen(
                    darkThemeEnabled = darkThemeEnabled,
                    secureModeEnabled = secureModeEnabled,
                    stepsTriggered = stepsTriggered,
                    statusMessage = statusMessage,
                    onBack = { finish() },
                    onOpenMaps = {
                        mapsTapCount += 1
                        stepsTriggered += 1
                        statusMessage = "Opened Maps — tap verified (#$mapsTapCount)"
                    },
                    onSendTransfer = {
                        transferTapCount += 1
                        stepsTriggered += 1
                        statusMessage = "Sent \$25 to Alex — action confirmed (#$transferTapCount)"
                    },
                    onToggleDarkTheme = { enabled ->
                        darkThemeEnabled = enabled
                        stepsTriggered += 1
                        statusMessage = if (enabled) "Dark Theme: ON" else "Dark Theme: OFF"
                    },
                    onToggleSecureMode = {
                        secureModeEnabled = !secureModeEnabled
                        stepsTriggered += 1
                        statusMessage = if (secureModeEnabled) {
                            "VaultBank Secure Mode ON — FLAG_SECURE active"
                        } else {
                            "VaultBank Secure Mode OFF — FLAG_SECURE cleared"
                        }
                    },
                    onReset = {
                        mapsTapCount = 0
                        transferTapCount = 0
                        stepsTriggered = 0
                        secureModeEnabled = false
                        darkThemeEnabled = true
                        statusMessage = "Test Lab reset — ready for next run."
                    },
                    onSelectFeedItem = { label ->
                        stepsTriggered += 1
                        statusMessage = "Selected: $label"
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
    }

    override fun onPause() {
        isForeground = false
        super.onPause()
    }

    companion object {
        @Volatile
        var isForeground: Boolean = false
    }
}

@Composable
private fun TestLabScreen(
    darkThemeEnabled: Boolean,
    secureModeEnabled: Boolean,
    stepsTriggered: Int,
    statusMessage: String,
    onBack: () -> Unit,
    onOpenMaps: () -> Unit,
    onSendTransfer: () -> Unit,
    onToggleDarkTheme: (Boolean) -> Unit,
    onToggleSecureMode: () -> Unit,
    onReset: () -> Unit,
    onSelectFeedItem: (String) -> Unit,
) {
    val bgCanvas = if (darkThemeEnabled) AeroColors.BgCanvas else AeroColors.LightBgCanvas
    val surface1 = if (darkThemeEnabled) AeroColors.BgSurface1 else AeroColors.LightSurface1
    val surface2 = if (darkThemeEnabled) AeroColors.BgSurface2 else AeroColors.LightSurface2
    val borderSubtle = if (darkThemeEnabled) AeroColors.BorderSubtle else AeroColors.LightBorderSubtle
    val textPrimary = if (darkThemeEnabled) AeroColors.TextPrimary else AeroColors.LightTextPrimary
    val textSecondary = if (darkThemeEnabled) AeroColors.TextSecondary else AeroColors.LightTextSecondary
    val textMuted = if (darkThemeEnabled) AeroColors.TextMuted else AeroColors.LightTextMuted

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bgCanvas),
    ) {
        // Sticky Top Bar with status bar scrim
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(bgCanvas)
                .statusBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(AeroSpace.CtaHeight)
                    .padding(horizontal = AeroSpace.Space16),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "AERO Test Lab",
                    style = AeroType.sectionTitle.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    color = textPrimary,
                )

                val backShape = RoundedCornerShape(AeroRadius.RadiusMd)
                Row(
                    modifier = Modifier
                        .height(40.dp)
                        .clip(backShape)
                        .background(surface2)
                        .border(1.dp, borderSubtle, backShape)
                        .semantics(mergeDescendants = true) { contentDescription = "Back" }
                        .clickable(role = Role.Button, onClick = onBack)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(AeroSpace.Space4),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = null,
                        tint = textPrimary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "Back",
                        style = AeroType.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = textPrimary,
                    )
                }
            }
            HorizontalDivider(thickness = 1.dp, color = borderSubtle)
        }

        // Scrollable Test Lab Controls & Activity Feed
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AeroSpace.Space16, vertical = AeroSpace.Space16)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(AeroSpace.Space16),
        ) {
            // Live Test Status Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AeroRadius.RadiusLg),
                color = surface1,
                border = BorderStroke(1.dp, AeroColors.AccentListening.copy(alpha = 0.55f)),
            ) {
                Column(modifier = Modifier.padding(AeroSpace.Space16)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "LIVE TEST STATUS",
                            style = AeroType.kicker,
                            color = AeroColors.AccentListening,
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(AeroRadius.RadiusSm))
                                .background(surface2)
                                .border(1.dp, borderSubtle, RoundedCornerShape(AeroRadius.RadiusSm))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(
                                text = "STEPS TRIGGERED: $stepsTriggered",
                                style = AeroType.mono.copy(fontSize = 10.sp),
                                color = textPrimary,
                            )
                        }
                    }
                    Spacer(Modifier.height(AeroSpace.Space8))
                    Text(
                        text = statusMessage,
                        style = AeroType.bodyMedium,
                        color = textPrimary,
                    )
                }
            }

            // Button 1: Open Maps
            AeroNeoPopButton(
                text = "Open Maps",
                onClick = onOpenMaps,
                variant = if (darkThemeEnabled) NeoPopVariant.PRIMARY else NeoPopVariant.OBSIDIAN,
                icon = AeroIcons.Map,
                height = 52.dp,
                modifier = Modifier.fillMaxWidth(),
                contentDescriptionText = "Open Maps",
            )

            // Button 2: Send $25 to Alex (Amber NeoPOP Confirmation Gate target)
            AeroNeoPopButton(
                text = "Send \$25 to Alex",
                onClick = onSendTransfer,
                variant = NeoPopVariant.AMBER,
                icon = AeroIcons.Payments,
                height = 52.dp,
                modifier = Modifier.fillMaxWidth(),
                contentDescriptionText = "Send \$25 to Alex",
            )

            // Control 3: Dark Theme Switch Card
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(AeroRadius.RadiusLg))
                    .semantics(mergeDescendants = true) { contentDescription = "Dark Theme" }
                    .toggleable(
                        value = darkThemeEnabled,
                        role = Role.Switch,
                        onValueChange = onToggleDarkTheme,
                    ),
                shape = RoundedCornerShape(AeroRadius.RadiusLg),
                color = surface1,
                border = BorderStroke(1.dp, borderSubtle),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AeroSpace.Space16, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Dark Theme",
                            style = AeroType.sectionTitle,
                            color = textPrimary,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (darkThemeEnabled) "Obsidian dark mode active" else "Light surface mode active",
                            style = AeroType.caption,
                            color = textSecondary,
                        )
                    }
                    Spacer(Modifier.width(AeroSpace.Space8))
                    Switch(
                        checked = darkThemeEnabled,
                        onCheckedChange = null,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = AeroColors.PrimaryOnFill,
                            checkedTrackColor = AeroColors.AccentActing,
                            uncheckedThumbColor = textPrimary,
                            uncheckedTrackColor = surface2,
                            uncheckedBorderColor = borderSubtle,
                        ),
                    )
                }
            }

            // Control 4: VaultBank Secure Mode Card (real FLAG_SECURE toggle)
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(AeroRadius.RadiusLg),
                color = if (darkThemeEnabled) Color(0xFF1A1012) else Color(0xFFFEF2F2),
                border = BorderStroke(
                    width = 1.dp,
                    color = if (secureModeEnabled) AeroColors.AccentDanger else AeroColors.AccentDanger.copy(alpha = 0.45f),
                ),
            ) {
                Column(
                    modifier = Modifier.padding(AeroSpace.Space16),
                    verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8),
                ) {
                    Text(
                        text = if (secureModeEnabled) {
                            "FLAG_SECURE: ACTIVE — Screen Capture Blacked Out"
                        } else {
                            "FLAG_SECURE: OFF — Tap below to test banking auto-pause"
                        },
                        style = AeroType.mono.copy(fontSize = 11.sp),
                        color = if (secureModeEnabled) AeroColors.AccentDanger else textSecondary,
                    )

                    AeroNeoPopButton(
                        text = if (secureModeEnabled) "Exit VaultBank Secure Mode" else "VaultBank Secure Mode",
                        onClick = onToggleSecureMode,
                        variant = NeoPopVariant.DANGER,
                        icon = Icons.Rounded.Lock,
                        height = AeroSpace.TouchTarget,
                        modifier = Modifier.fillMaxWidth(),
                        contentDescriptionText = "VaultBank Secure Mode",
                    )

                    AnimatedVisibility(visible = secureModeEnabled) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(AeroRadius.RadiusMd))
                                .background(if (darkThemeEnabled) Color(0xFF2B1418) else Color(0xFFFEE2E2))
                                .border(1.dp, AeroColors.AccentDanger, RoundedCornerShape(AeroRadius.RadiusMd))
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = AeroIcons.AccountBalance,
                                contentDescription = null,
                                tint = AeroColors.AccentDanger,
                                modifier = Modifier.size(20.dp),
                            )
                            Column {
                                Text(
                                    text = "VaultBank Checking ••4821",
                                    style = AeroType.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                    color = if (darkThemeEnabled) Color(0xFFFECACA) else Color(0xFF7F1D1D),
                                )
                                Text(
                                    text = "Protected screen — FLAG_SECURE active",
                                    style = AeroType.caption,
                                    color = if (darkThemeEnabled) Color(0xFFFCA5A5) else Color(0xFF991B1B),
                                )
                            }
                        }
                    }
                }
            }

            // Reset Test Lab Button
            AeroNeoPopButton(
                text = "Reset Test Lab",
                onClick = onReset,
                variant = NeoPopVariant.OBSIDIAN,
                icon = Icons.Rounded.Refresh,
                height = AeroSpace.TouchTarget,
                modifier = Modifier.fillMaxWidth(),
                contentDescriptionText = "Reset Test Lab",
            )

            Spacer(Modifier.height(AeroSpace.Space8))

            // Scrollable 10-item Activity Feed
            Text(
                text = "SCROLLABLE ACTIVITY FEED",
                style = AeroType.kicker,
                color = textMuted,
            )

            Column(verticalArrangement = Arrangement.spacedBy(AeroSpace.Space8)) {
                FEED_ITEMS.forEach { label ->
                    val itemShape = RoundedCornerShape(AeroRadius.RadiusMd)
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(itemShape)
                            .semantics { contentDescription = label }
                            .clickable { onSelectFeedItem(label) },
                        shape = itemShape,
                        color = surface1,
                        border = BorderStroke(1.dp, borderSubtle),
                    ) {
                        Text(
                            text = label,
                            style = AeroType.body,
                            color = textPrimary,
                            modifier = Modifier.padding(AeroSpace.Space16),
                        )
                    }
                }
            }

            Spacer(Modifier.height(AeroSpace.Space24))
        }
    }
}

private val FEED_ITEMS = listOf(
    "Receipt #1 · Blue Bottle Coffee",
    "Receipt #2 · Metro Transit Pass",
    "Note #3 · Weekend Hiking Checklist",
    "Reminder #4 · Dentist at 3:00 PM",
    "Receipt #5 · Fresh Market Groceries",
    "Trip #6 · Airport Express Ticket",
    "Note #7 · Packing List",
    "Receipt #8 · Bookshop Order",
    "Reminder #9 · Call Mom on Sunday",
    "Note #10 · Bottom of Test Feed",
)
