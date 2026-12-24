package com.skydive.mobile.system

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class SkydiveAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
}
