package com.skydive.mobile.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * Deterministic on-device Test Lab activity with real clickable views for emulator
 * and user verification of Act Mode, Guide Mode, Confirmation Gate, Scrolling, and
 * real Android FLAG_SECURE blackout / auto-pause.
 */
class FixtureActivity : AppCompatActivity() {

    private lateinit var rootScroll: ScrollView
    private lateinit var headerTitle: TextView
    private lateinit var statusCard: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var secureBadge: TextView
    private lateinit var vaultBalanceCard: LinearLayout
    private lateinit var darkThemeSwitch: SwitchCompat
    private lateinit var secureModeButton: TextView

    private var mapsTapCount = 0
    private var transferTapCount = 0
    private var secureModeEnabled = false
    private var darkThemeEnabled = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildLayout())
        applyThemePalette()
        applySecureModeUi()
    }

    override fun onResume() {
        super.onResume()
        isForeground = true
    }

    override fun onPause() {
        isForeground = false
        super.onPause()
    }

    private fun buildLayout(): View {
        rootScroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val baseLeft = dp(18)
        val baseTop = dp(22)
        val baseRight = dp(18)
        val baseBottom = dp(36)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(baseLeft, baseTop, baseRight, baseBottom)
        }

        // Header bar
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
        }
        headerTitle = TextView(this).apply {
            text = "Skydive Test Lab"
            textSize = 22f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val backBtn = makeActionButton("Back", Color.parseColor("#334155"), Color.WHITE) {
            finish()
        }
        headerRow.addView(headerTitle)
        headerRow.addView(backBtn, LinearLayout.LayoutParams(dp(78), dp(40)))
        content.addView(headerRow)

        // Live verification status banner
        statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
        }
        statusCard.addView(
            TextView(this).apply {
                text = "Live Test Status"
                setTextColor(Color.parseColor("#38BDF8"))
                textSize = 12.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            },
        )
        statusText = TextView(this).apply {
            text = "Ready — tap any control or test Skydive commands here."
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, dp(4), 0, 0)
        }
        statusCard.addView(statusText)
        content.addView(statusCard)

        // Button 1: Open Maps (safe navigation action)
        content.addView(
            makeActionButton("Open Maps", Color.parseColor("#2563EB"), Color.WHITE) {
                mapsTapCount += 1
                statusText.text = "Opened Maps — tap verified (#$mapsTapCount)"
            }.apply {
                contentDescription = "Open Maps"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(52),
                ).apply { bottomMargin = dp(12) }
            },
        )

        // Button 2: Send $25 to Alex (irreversible financial action for Confirmation Gate testing)
        content.addView(
            makeActionButton("Send \$25 to Alex", Color.parseColor("#D97706"), Color.WHITE) {
                transferTapCount += 1
                statusText.text = "Sent \$25 to Alex — action confirmed (#$transferTapCount)"
            }.apply {
                contentDescription = "Send \$25 to Alex"
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(52),
                ).apply { bottomMargin = dp(12) }
            },
        )

        // Control 3: Real Dark Theme Switch (for Guide Mode highlight & toggle tests)
        val switchCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRect(Color.parseColor("#141C2B"), dp(14), Color.parseColor("#24314A"), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        darkThemeSwitch = SwitchCompat(this).apply {
            text = "Dark Theme"
            contentDescription = "Dark Theme"
            isChecked = darkThemeEnabled
            setTextColor(Color.WHITE)
            textSize = 15.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setOnCheckedChangeListener { _, isChecked ->
                darkThemeEnabled = isChecked
                applyThemePalette()
                statusText.text = if (isChecked) "Dark Theme: ON" else "Dark Theme: OFF"
            }
        }
        switchCard.addView(darkThemeSwitch)
        content.addView(switchCard)

        // Control 4: VaultBank Secure Mode (toggles real Android FLAG_SECURE)
        val secureCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = roundedRect(Color.parseColor("#1F1215"), dp(14), Color.parseColor("#7F1D1D"), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
        }
        secureBadge = TextView(this).apply {
            textSize = 12.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        }
        secureModeButton = makeActionButton("VaultBank Secure Mode", Color.parseColor("#DC2626"), Color.WHITE) {
            toggleSecureMode()
        }.apply {
            contentDescription = "VaultBank Secure Mode"
        }
        vaultBalanceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedRect(Color.parseColor("#2B161B"), dp(10), Color.parseColor("#EF4444"), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(10) }
        }
        vaultBalanceCard.addView(
            TextView(this).apply {
                text = "VaultBank Checking ·••4821\nProtected screen — FLAG_SECURE active"
                setTextColor(Color.parseColor("#FECACA"))
                textSize = 13.5f
            },
        )
        secureCard.addView(secureBadge)
        secureCard.addView(secureModeButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        secureCard.addView(vaultBalanceCard)
        content.addView(secureCard)

        // Reset button
        content.addView(
            makeActionButton("Reset Test Lab", Color.parseColor("#1E293B"), Color.parseColor("#CBD5E1")) {
                mapsTapCount = 0
                transferTapCount = 0
                if (secureModeEnabled) toggleSecureMode()
                if (!darkThemeEnabled) darkThemeSwitch.isChecked = true
                statusText.text = "Test Lab reset — ready for next run."
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44),
                ).apply { bottomMargin = dp(20) }
            },
        )

        // Deterministic scrollable items so Scroll Up/Down commands can be verified cleanly.
        content.addView(
            TextView(this).apply {
                text = "Scrollable Activity Feed"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 13.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setPadding(0, 0, 0, dp(8))
            },
        )
        val sampleItems = listOf(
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
        sampleItems.forEach { label ->
            content.addView(
                TextView(this).apply {
                    text = label
                    setTextColor(Color.parseColor("#E2E8F0"))
                    textSize = 14.5f
                    setPadding(dp(14), dp(14), dp(14), dp(14))
                    background = roundedRect(Color.parseColor("#141C2B"), dp(12), Color.parseColor("#24314A"), dp(1))
                    setOnClickListener { statusText.text = "Selected: $label" }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) }
                },
            )
        }

        rootScroll.addView(content)
        ViewCompat.setOnApplyWindowInsetsListener(rootScroll) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            content.setPadding(
                baseLeft + insets.left,
                baseTop + insets.top,
                baseRight + insets.right,
                baseBottom + insets.bottom,
            )
            windowInsets
        }
        return rootScroll
    }

    private fun toggleSecureMode() {
        secureModeEnabled = !secureModeEnabled
        if (secureModeEnabled) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE,
            )
            statusText.text = "VaultBank Secure Mode ON — FLAG_SECURE active"
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            statusText.text = "VaultBank Secure Mode OFF — FLAG_SECURE cleared"
        }
        applySecureModeUi()
    }

    private fun applySecureModeUi() {
        if (secureModeEnabled) {
            secureBadge.text = "FLAG_SECURE: ACTIVE — Screen Capture Blacked Out"
            secureBadge.setTextColor(Color.parseColor("#FCA5A5"))
            secureModeButton.text = "Exit VaultBank Secure Mode"
            vaultBalanceCard.visibility = View.VISIBLE
        } else {
            secureBadge.text = "FLAG_SECURE: OFF — Tap below to test banking auto-pause"
            secureBadge.setTextColor(Color.parseColor("#CBD5E1"))
            secureModeButton.text = "VaultBank Secure Mode"
            vaultBalanceCard.visibility = View.GONE
        }
    }

    private fun applyThemePalette() {
        if (darkThemeEnabled) {
            rootScroll.setBackgroundColor(Color.parseColor("#0B101B"))
            headerTitle.setTextColor(Color.WHITE)
            statusCard.background = roundedRect(Color.parseColor("#141C2B"), dp(14), Color.parseColor("#38BDF8"), dp(1))
            statusText.setTextColor(Color.WHITE)
        } else {
            rootScroll.setBackgroundColor(Color.parseColor("#F1F5F9"))
            headerTitle.setTextColor(Color.parseColor("#0F172A"))
            statusCard.background = roundedRect(Color.parseColor("#1E293B"), dp(14), Color.parseColor("#0284C7"), dp(1))
            statusText.setTextColor(Color.WHITE)
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !darkThemeEnabled
            isAppearanceLightNavigationBars = !darkThemeEnabled
        }
    }

    private fun makeActionButton(
        label: String,
        fillColor: Int,
        textColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(this).apply {
        text = label
        setTextColor(textColor)
        textSize = 15f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        gravity = Gravity.CENTER
        background = roundedRect(fillColor, dp(14))
        setOnClickListener { onClick() }
    }

    private fun roundedRect(
        fillColor: Int,
        radiusPx: Int,
        strokeColor: Int? = null,
        strokeWidthPx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fillColor)
        cornerRadius = radiusPx.toFloat()
        if (strokeColor != null && strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        @Volatile
        var isForeground: Boolean = false
    }
}
