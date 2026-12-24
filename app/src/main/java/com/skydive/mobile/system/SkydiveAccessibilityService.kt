package com.skydive.mobile.system

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.skydive.mobile.core.model.ActionResult
import com.skydive.mobile.core.model.OverlayRenderer
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Accessibility bridge providing UI hierarchy capture, gesture injection, text input fallback,
 * hard-stop hardware key interception, and TYPE_ACCESSIBILITY_OVERLAY hosting.
 */
class SkydiveAccessibilityService : AccessibilityService() {

    private data class NodeLocator(
        val bounds: UiRect,
        val viewId: String,
        val editable: Boolean,
        val editableOrdinal: Int,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connected = AtomicBoolean(false)
    private val activeGestures = Collections.newSetFromMap(
        ConcurrentHashMap<CancellableContinuation<ActionResult>, Boolean>(),
    )
    private val lastNodeLocators = ConcurrentHashMap<Int, NodeLocator>()

    @Volatile
    private var consumedVolumeDown: Boolean = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connected.set(true)
        runOnMain {
            overlayRenderer?.attach(this)
        }
        onServiceConnectionChanged?.invoke(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.isPassword && isActivelyRunning()) {
            val pkg = event.packageName?.toString().orEmpty()
            onSecureScreenDetected?.invoke(pkg, "Password input detected")
        }
    }

    override fun onInterrupt() {
        abortAllGestures()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        teardownConnection()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        teardownConnection()
        super.onDestroy()
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.action == KeyEvent.ACTION_DOWN && isActivelyRunning()) {
                consumedVolumeDown = true
                abortAllGestures()
                onHardStopRequested?.invoke("Volume Down pressed")
                return true
            }
            if (event.action == KeyEvent.ACTION_UP && consumedVolumeDown) {
                consumedVolumeDown = false
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    fun currentForegroundPackage(): String = runCatching {
        val root = rootInActiveWindow ?: return@runCatching ""
        try {
            root.packageName?.toString().orEmpty()
        } finally {
            recycleLegacy(root)
        }
    }.getOrDefault("")

    fun captureUiNodes(maxNodes: Int = 48): Triple<String, List<UiNode>, Boolean> {
        val root = findActiveRootNode() ?: return Triple("", emptyList(), false)
        val packageName = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        val captured = ArrayList<UiNode>(maxNodes.coerceAtLeast(0))
        val locators = HashMap<Int, NodeLocator>()
        var hasSensitiveNode = false
        var editableOrdinal = 0
        var visited = 0

        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return
            visited++

            val isPwd = runCatching { node.isPassword }.getOrDefault(false)
            val isSens = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { node.isAccessibilityDataSensitive }.getOrDefault(false)
            } else {
                false
            }
            if (isPwd || isSens) {
                hasSensitiveNode = true
            }

            val rect = Rect()
            val gotBounds = runCatching {
                node.getBoundsInScreen(rect)
                true
            }.getOrDefault(false)
            val visible = gotBounds &&
                runCatching { node.isVisibleToUser }.getOrDefault(false) &&
                rect.width() > 0 &&
                rect.height() > 0 &&
                rect.right > 0 &&
                rect.bottom > 0

            val clickable = runCatching { node.isClickable }.getOrDefault(false)
            val editable = runCatching { node.isEditable }.getOrDefault(false)
            val scrollable = runCatching { node.isScrollable }.getOrDefault(false)
            val checkable = runCatching { node.isCheckable }.getOrDefault(false)
            val checked = runCatching { node.isChecked }.getOrDefault(false)

            val rawText = if (isPwd || isSens) {
                ""
            } else {
                runCatching { node.text?.toString()?.trim().orEmpty() }.getOrDefault("")
            }
            val rawDesc = if (isPwd || isSens) {
                ""
            } else {
                runCatching { node.contentDescription?.toString()?.trim().orEmpty() }.getOrDefault("")
            }
            val viewId = runCatching { node.viewIdResourceName.orEmpty() }.getOrDefault("")
            val className = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")

            if (visible && editable) {
                editableOrdinal++
            }

            val shouldInclude = visible &&
                captured.size < maxNodes &&
                (clickable || editable || scrollable || checkable || rawText.isNotEmpty() || rawDesc.isNotEmpty())

            if (shouldInclude) {
                val id = captured.size + 1
                val uiRect = UiRect(rect.left, rect.top, rect.right, rect.bottom)
                captured.add(
                    UiNode(
                        id = id,
                        text = rawText,
                        contentDesc = rawDesc,
                        viewId = viewId,
                        className = className,
                        bounds = uiRect,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checkable = checkable,
                        checked = checked,
                        isPassword = isPwd,
                        isSensitive = isSens,
                    ),
                )
                locators[id] = NodeLocator(
                    bounds = uiRect,
                    viewId = viewId,
                    editable = editable,
                    editableOrdinal = if (editable) editableOrdinal else -1,
                )
            }

            val childCount = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until childCount) {
                if (visited >= MAX_TRAVERSAL_NODES) break
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                try {
                    visit(child, depth + 1)
                } finally {
                    recycleLegacy(child)
                }
            }
        }

        try {
            visit(root, 0)
        } finally {
            recycleLegacy(root)
        }

        lastNodeLocators.clear()
        lastNodeLocators.putAll(locators)

        if (hasSensitiveNode) {
            onSecureScreenDetected?.invoke(packageName, "Sensitive or password field detected")
        }

        return Triple(packageName, captured, hasSensitiveNode)
    }

    suspend fun performTap(x: Int, y: Int, durationMs: Long = 60L): ActionResult {
        val safeX = x.coerceAtLeast(0).toFloat()
        val safeY = y.coerceAtLeast(0).toFloat()
        val safeDuration = durationMs.coerceIn(10L, 5_000L)
        val path = Path().apply {
            moveTo(safeX, safeY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspending(gesture, "Tap ($x, $y)")
    }

    suspend fun performSwipe(
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Long = 280L,
    ): ActionResult {
        val sx = startX.coerceAtLeast(0).toFloat()
        val sy = startY.coerceAtLeast(0).toFloat()
        val ex = endX.coerceAtLeast(0).toFloat()
        val ey = endY.coerceAtLeast(0).toFloat()
        val safeDuration = durationMs.coerceIn(40L, 5_000L)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGestureSuspending(gesture, "Swipe ($startX,$startY)->($endX,$endY)")
    }

    fun performTypeText(text: String, submit: Boolean, targetNodeId: Int? = null): ActionResult {
        val startedAt = SystemClock.elapsedRealtime()

        // Ensure the intended target field is focused before headless IME commits text.
        if (targetNodeId != null) {
            focusTargetNode(targetNodeId)
        }

        // Prefer headless IME for reliable atomic Unicode / emoji input when active.
        if (SkydiveImeService.isActive() && SkydiveImeService.commitAtomicText(text, submit)) {
            return ActionResult(
                succeeded = true,
                message = "Committed text via headless IME",
                dispatchMs = elapsedSince(startedAt),
            )
        }

        val root = findActiveRootNode()
            ?: return ActionResult(
                succeeded = false,
                message = "No active window available for text input",
                dispatchMs = elapsedSince(startedAt),
            )

        return try {
            val targetNode = resolveTargetEditableNode(root, targetNodeId)
                ?: return ActionResult(
                    succeeded = false,
                    message = "No editable field found on screen",
                    dispatchMs = elapsedSince(startedAt),
                )

            try {
                if (!runCatching { targetNode.isFocused }.getOrDefault(false)) {
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                }
                val args = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                }
                val setOk = runCatching {
                    targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                }.getOrDefault(false)
                if (setOk && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching {
                        targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    }
                }
                ActionResult(
                    succeeded = setOk,
                    message = if (setOk) "Set text via accessibility node" else "ACTION_SET_TEXT rejected",
                    dispatchMs = elapsedSince(startedAt),
                )
            } finally {
                if (targetNode !== root) {
                    recycleLegacy(targetNode)
                }
            }
        } finally {
            recycleLegacy(root)
        }
    }

    private fun focusTargetNode(targetNodeId: Int) {
        val locator = lastNodeLocators[targetNodeId] ?: return
        val root = findActiveRootNode() ?: return
        try {
            val targetNode = findNodeMatchingLocator(root, locator) ?: return
            try {
                val alreadyFocused = runCatching { targetNode.isFocused }.getOrDefault(false)
                if (!alreadyFocused) {
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                } else if (SkydiveImeService.isActive() && !SkydiveImeService.hasInputConnection()) {
                    runCatching { targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                }
            } finally {
                if (targetNode !== root) {
                    recycleLegacy(targetNode)
                }
            }
        } finally {
            recycleLegacy(root)
        }
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun abortAllGestures() {
        val pending = activeGestures.toList()
        activeGestures.clear()
        for (continuation in pending) {
            if (continuation.isActive) {
                continuation.resume(
                    ActionResult(
                        succeeded = false,
                        message = "Gesture aborted",
                        interruptedByUser = true,
                    ),
                )
            }
        }
    }

    private suspend fun dispatchGestureSuspending(
        gesture: GestureDescription,
        label: String,
    ): ActionResult = suspendCancellableCoroutine { cont ->
        val startedAt = SystemClock.elapsedRealtime()
        activeGestures.add(cont)
        cont.invokeOnCancellation {
            activeGestures.remove(cont)
        }

        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                activeGestures.remove(cont)
                if (cont.isActive) {
                    cont.resume(
                        ActionResult(
                            succeeded = true,
                            message = "$label completed",
                            dispatchMs = elapsedSince(startedAt),
                        ),
                    )
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                activeGestures.remove(cont)
                onHardStopRequested?.invoke("User touched screen")
                if (cont.isActive) {
                    cont.resume(
                        ActionResult(
                            succeeded = false,
                            message = "Interrupted by user touch",
                            dispatchMs = elapsedSince(startedAt),
                            interruptedByUser = true,
                        ),
                    )
                }
            }
        }

        val dispatched = runCatching {
            dispatchGesture(gesture, callback, null)
        }.getOrDefault(false)

        if (!dispatched) {
            activeGestures.remove(cont)
            if (cont.isActive) {
                cont.resume(
                    ActionResult(
                        succeeded = false,
                        message = "$label rejected by system",
                        dispatchMs = elapsedSince(startedAt),
                    ),
                )
            }
        }
    }

    private fun findActiveRootNode(): AccessibilityNodeInfo? {
        runCatching { rootInActiveWindow }.getOrNull()?.let { return it }

        val windowList = runCatching { windows }.getOrNull().orEmpty()
        var bestAppWindow: AccessibilityWindowInfo? = null
        for (window in windowList) {
            val type = runCatching { window.type }.getOrNull() ?: continue
            if (type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) {
                continue
            }
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val activeOrFocused = runCatching { window.isFocused || window.isActive }.getOrDefault(false)
                if (activeOrFocused) {
                    runCatching { window.root }.getOrNull()?.let { return it }
                }
                val bestLayer = bestAppWindow?.let { runCatching { it.layer }.getOrDefault(Int.MIN_VALUE) } ?: Int.MIN_VALUE
                val currentLayer = runCatching { window.layer }.getOrDefault(Int.MIN_VALUE)
                if (bestAppWindow == null || currentLayer > bestLayer) {
                    bestAppWindow = window
                }
            }
        }
        return bestAppWindow?.let { runCatching { it.root }.getOrNull() }
    }

    private fun resolveTargetEditableNode(
        root: AccessibilityNodeInfo,
        targetNodeId: Int?,
    ): AccessibilityNodeInfo? {
        if (targetNodeId != null) {
            val locator = lastNodeLocators[targetNodeId]
            if (locator != null) {
                findNodeMatchingLocator(root, locator)?.let { return it }
            }
        }

        runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()?.let { focused ->
            if (runCatching { focused.isEditable }.getOrDefault(false)) {
                return focused
            }
            if (focused !== root) {
                recycleLegacy(focused)
            }
        }

        return findFirstVisibleEditable(root)
    }

    private fun findNodeMatchingLocator(
        root: AccessibilityNodeInfo,
        locator: NodeLocator,
    ): AccessibilityNodeInfo? {
        var editableSeen = 0
        var visited = 0

        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return null
            visited++

            val rect = Rect()
            val gotBounds = runCatching {
                node.getBoundsInScreen(rect)
                true
            }.getOrDefault(false)
            val visible = gotBounds &&
                runCatching { node.isVisibleToUser }.getOrDefault(false) &&
                rect.width() > 0 &&
                rect.height() > 0
            val editable = runCatching { node.isEditable }.getOrDefault(false)

            if (visible && editable) {
                editableSeen++
            }

            val boundsMatch = rect.left == locator.bounds.left &&
                rect.top == locator.bounds.top &&
                rect.right == locator.bounds.right &&
                rect.bottom == locator.bounds.bottom
            val viewIdRes = runCatching { node.viewIdResourceName }.getOrNull()
            val viewIdMatch = locator.viewId.isNotEmpty() && viewIdRes == locator.viewId
            val ordinalMatch = locator.editableOrdinal > 0 && editable && editableSeen == locator.editableOrdinal

            if (visible && (editable || !locator.editable) && (boundsMatch || viewIdMatch || ordinalMatch)) {
                return node
            }

            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (found !== child) {
                        recycleLegacy(child)
                    }
                    return found
                }
                recycleLegacy(child)
            }
            return null
        }

        return search(root, 0)
    }

    private fun findFirstVisibleEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var visited = 0

        fun search(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (visited >= MAX_TRAVERSAL_NODES || depth > MAX_TRAVERSAL_DEPTH) return null
            visited++
            if (runCatching { node.isVisibleToUser && node.isEditable }.getOrDefault(false)) {
                return node
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = search(child, depth + 1)
                if (found != null) {
                    if (found !== child) {
                        recycleLegacy(child)
                    }
                    return found
                }
                recycleLegacy(child)
            }
            return null
        }

        return search(root, 0)
    }

    private fun teardownConnection() {
        if (!connected.compareAndSet(true, false)) return
        consumedVolumeDown = false
        abortAllGestures()
        lastNodeLocators.clear()
        runOnMain {
            overlayRenderer?.detach()
        }
        if (instance === this) {
            instance = null
        }
        onServiceConnectionChanged?.invoke(false)
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun recycleLegacy(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            runCatching { node.recycle() }
        }
    }

    private fun elapsedSince(startedAtMs: Long): Long =
        (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)

    companion object {
        private const val MAX_TRAVERSAL_NODES = 400
        private const val MAX_TRAVERSAL_DEPTH = 24

        @Volatile
        var instance: SkydiveAccessibilityService? = null

        @Volatile
        var onHardStopRequested: ((String) -> Unit)? = null

        @Volatile
        var onSecureScreenDetected: ((String, String) -> Unit)? = null

        @Volatile
        var onServiceConnectionChanged: ((Boolean) -> Unit)? = null

        @Volatile
        var isActivelyRunning: () -> Boolean = { false }

        @Volatile
        var overlayRenderer: OverlayRenderer? = null
            set(value) {
                val previous = field
                field = value
                val activeService = instance
                if (activeService != null && previous !== value) {
                    activeService.runOnMain {
                        previous?.detach()
                        value?.attach(activeService)
                    }
                }
            }
    }
}
