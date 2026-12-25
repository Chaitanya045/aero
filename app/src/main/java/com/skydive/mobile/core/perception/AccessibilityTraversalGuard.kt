package com.skydive.mobile.core.perception

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.safety.PiiRedactor
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Diagnostics from bounded multi-window tree traversal and priority-budgeted pruning.
 */
data class TraversalStats(
    val visitedNodes: Int,
    val droppedCycles: Int,
    val droppedMaxDepth: Int,
    val droppedClipped: Int,
    val mergedCardChildren: Int,
    val totalInteractiveFound: Int,
    val totalContextFound: Int,
    val keptInteractive: Int,
    val keptContext: Int,
)

/**
 * Output of [AccessibilityTraversalGuard.traverse].
 */
data class TraversalResult(
    val nodes: List<UiNode>,
    val stats: TraversalStats,
)

/**
 * Pure-Kotlin bounded accessibility tree guard and priority-budgeted pruner:
 * - Hard depth-128 cap + identity cycle guard (`Set<Long>` on `node.identityHash`).
 * - Off-screen & zero-area viewport clipping.
 * - Clickable-card child static text collapsing into one interactive node.
 * - Stable deterministic `uid` generation.
 * - Priority-budgeted 72 interactive + 24 semantic context pruning so static text
 *   NEVER starves bottom interactive controls.
 * - Unified `0..999` normalized coordinate conversion helpers.
 */
class AccessibilityTraversalGuard(
    private val maxDepth: Int = MAX_DEPTH,
) {

    fun traverse(
        resolved: ResolvedWindows,
        screenWidth: Int,
        screenHeight: Int,
        maxInteractive: Int = DEFAULT_MAX_INTERACTIVE,
        maxContext: Int = DEFAULT_MAX_CONTEXT,
    ): TraversalResult {
        val safeW = screenWidth.coerceAtLeast(1)
        val safeH = screenHeight.coerceAtLeast(1)

        val visitedIds = HashSet<Long>()
        val candidates = mutableListOf<UiNode>()

        var visitedNodes = 0
        var droppedCycles = 0
        var droppedMaxDepth = 0
        var droppedClipped = 0
        var mergedCardChildren = 0
        var nextTempId = 1

        fun collectStaticLabels(node: RawUiNode, depth: Int, out: MutableList<String>) {
            if (depth > maxDepth) {
                droppedMaxDepth++
                return
            }
            if (!node.visibleToUser) return
            if (node.isPassword || node.isSensitive) {
                // Never copy password/sensitive child text into parent card's mergedText;
                // leave for normal DFS emission so isPassword/isSensitive flags remain intact.
                return
            }
            if (!visitedIds.add(node.identityHash)) {
                droppedCycles++
                return
            }
            visitedNodes++

            val primary = node.text.trim().ifBlank { node.contentDesc.trim() }
            if (primary.isNotBlank() && primary !in out) {
                out.add(primary)
            }
            for (child in node.children) {
                if (isInteractiveRaw(child) || child.isPassword || child.isSensitive) {
                    // Leave independent interactive or sensitive children for normal traversal!
                    continue
                }
                mergedCardChildren++
                collectStaticLabels(child, depth + 1, out)
            }
        }

        fun dfs(
            node: RawUiNode,
            depth: Int,
            windowLayer: Int,
            windowType: String,
            windowPackage: String,
        ) {
            if (depth > maxDepth) {
                droppedMaxDepth++
                return
            }
            if (!visitedIds.add(node.identityHash)) {
                droppedCycles++
                return
            }
            visitedNodes++

            if (!node.visibleToUser) {
                droppedClipped++
                return
            }

            val clippedBounds = clipToViewport(node.bounds, safeW, safeH)
            if (clippedBounds == null) {
                droppedClipped++
                return
            }

            val interactive = isInteractiveRaw(node)
            val isClickableCard = node.clickable &&
                !node.editable &&
                !node.scrollable &&
                !node.isPassword &&
                !node.isSensitive &&
                node.children.isNotEmpty()

            var mergedText = node.text.trim()
            val interactiveChildrenToVisit = mutableListOf<RawUiNode>()

            if (isClickableCard) {
                val collected = mutableListOf<String>()
                if (mergedText.isNotBlank()) collected.add(mergedText)
                val descTrim = node.contentDesc.trim()
                if (descTrim.isNotBlank() && descTrim !in collected) collected.add(descTrim)

                for (child in node.children) {
                    if (isInteractiveRaw(child) || child.isPassword || child.isSensitive) {
                        interactiveChildrenToVisit.add(child)
                    } else {
                        mergedCardChildren++
                        collectStaticLabels(child, depth + 1, collected)
                        // Still collect any deeply nested interactive or sensitive child inside non-interactive wrappers.
                        findNestedInteractive(child, depth + 1, interactiveChildrenToVisit, HashSet())
                    }
                }
                if (collected.isNotEmpty()) {
                    mergedText = collected.joinToString(" · ")
                }
            }

            val effectivePkg = node.packageName.ifBlank { windowPackage }
            val hasSemanticContent = mergedText.isNotBlank() ||
                node.contentDesc.isNotBlank() ||
                node.hint.isNotBlank() ||
                node.stateDesc.isNotBlank()

            if (interactive || hasSemanticContent || node.isPassword || node.isSensitive) {
                val normBounds = toNormalizedRect(clippedBounds, safeW, safeH)
                val labelForUid = mergedText.ifBlank {
                    node.contentDesc.trim().ifBlank { node.hint.trim() }
                }
                val uid = computeStableUid(
                    packageName = effectivePkg,
                    windowType = windowType,
                    windowLayer = windowLayer,
                    viewId = node.viewId,
                    className = node.className,
                    label = labelForUid,
                    normalizedBounds = normBounds,
                )
                candidates.add(
                    UiNode(
                        id = nextTempId++,
                        text = mergedText,
                        contentDesc = node.contentDesc.trim(),
                        viewId = node.viewId,
                        className = node.className,
                        bounds = clippedBounds,
                        clickable = node.clickable,
                        editable = node.editable,
                        scrollable = node.scrollable,
                        checkable = node.checkable,
                        checked = node.checked,
                        isPassword = node.isPassword,
                        isSensitive = node.isSensitive,
                        enabled = node.enabled,
                        focused = node.focused,
                        hint = node.hint.trim(),
                        stateDesc = node.stateDesc.trim(),
                        windowLayer = windowLayer,
                        windowType = windowType,
                        uid = uid,
                    ),
                )
            }

            if (isClickableCard) {
                for (interactiveChild in interactiveChildrenToVisit) {
                    dfs(interactiveChild, depth + 1, windowLayer, windowType, windowPackage)
                }
            } else {
                for (child in node.children) {
                    dfs(child, depth + 1, windowLayer, windowType, windowPackage)
                }
            }
        }

        for (window in resolved.windows) {
            val root = window.root ?: continue
            dfs(
                node = root,
                depth = 0,
                windowLayer = window.layer,
                windowType = window.windowType,
                windowPackage = window.packageName,
            )
        }

        val totalInteractiveFound = candidates.count { isInteractiveUiNode(it) }
        val totalContextFound = candidates.size - totalInteractiveFound

        val pruned = selectWithPriorityBudget(
            nodes = candidates,
            screenWidth = safeW,
            screenHeight = safeH,
            maxInteractive = maxInteractive,
            maxContext = maxContext,
            reassignSequentialIds = true,
        )

        val keptInteractive = pruned.count { isInteractiveUiNode(it) }
        val keptContext = pruned.size - keptInteractive

        return TraversalResult(
            nodes = pruned,
            stats = TraversalStats(
                visitedNodes = visitedNodes,
                droppedCycles = droppedCycles,
                droppedMaxDepth = droppedMaxDepth,
                droppedClipped = droppedClipped,
                mergedCardChildren = mergedCardChildren,
                totalInteractiveFound = totalInteractiveFound,
                totalContextFound = totalContextFound,
                keptInteractive = keptInteractive,
                keptContext = keptContext,
            ),
        )
    }

    /**
     * Applies viewport clipping and 72-interactive + 24-context priority budgeting to a flat
     * [UiNode] list (such as [ScreenSnapshot.nodes]), preserving each node's original [UiNode.id].
     */
    fun pruneFlatNodes(
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        maxInteractive: Int = DEFAULT_MAX_INTERACTIVE,
        maxContext: Int = DEFAULT_MAX_CONTEXT,
    ): List<UiNode> {
        val safeW = screenWidth.coerceAtLeast(1)
        val safeH = screenHeight.coerceAtLeast(1)
        val visible = nodes.mapNotNull { node ->
            val clipped = clipToViewport(node.bounds, safeW, safeH) ?: return@mapNotNull null
            if (clipped == node.bounds) node else node.copy(bounds = clipped)
        }
        return selectWithPriorityBudget(
            nodes = visible,
            screenWidth = safeW,
            screenHeight = safeH,
            maxInteractive = maxInteractive,
            maxContext = maxContext,
            reassignSequentialIds = false,
        )
    }

    /**
     * Formats a [ScreenSnapshot] using priority-budgeted pruning (72 interactive + 24 context)
     * and unified `0..999` normalized coordinates.
     */
    fun formatPriorityTreePrompt(
        snapshot: ScreenSnapshot,
        maxInteractive: Int = DEFAULT_MAX_INTERACTIVE,
        maxContext: Int = DEFAULT_MAX_CONTEXT,
    ): String {
        val safeW = snapshot.screenWidth.coerceAtLeast(1)
        val safeH = snapshot.screenHeight.coerceAtLeast(1)
        val pruned = pruneFlatNodes(
            nodes = snapshot.nodes,
            screenWidth = safeW,
            screenHeight = safeH,
            maxInteractive = maxInteractive,
            maxContext = maxContext,
        )
        return buildString {
            append("Package: ").append(snapshot.packageName)
                .append(" (").append(safeW).append('x').append(safeH).append(") [Coords: 0..999]\n")
            pruned.forEach { n ->
                val norm = toNormalizedRect(n.bounds, safeW, safeH)
                val safeLabel = PiiRedactor.escapeUntrustedDelimiters(
                    PiiRedactor.stripInvisibleChars(n.displayLabel),
                ).take(80)
                append('[').append(n.id).append("] ")
                when {
                    n.editable -> append("INPUT ")
                    n.checkable -> append("CHECK ")
                    n.clickable -> append("BTN ")
                    n.scrollable -> append("SCROLL ")
                    else -> append("TXT ")
                }
                append('"').append(safeLabel).append('"')
                append(" @(").append(norm.left).append(',').append(norm.top)
                    .append(',').append(norm.right).append(',').append(norm.bottom).append(')')
                if (n.checkable) append(if (n.checked) " [ON]" else " [OFF]")
                if (!n.enabled) append(" [DISABLED]")
                if (n.focused) append(" [FOCUSED]")
                if (n.hint.isNotBlank() && !n.hint.equals(n.text, ignoreCase = true)) {
                    val safeHint = PiiRedactor.escapeUntrustedDelimiters(
                        PiiRedactor.stripInvisibleChars(n.hint),
                    ).take(40)
                    append(" hint=\"").append(safeHint).append('"')
                }
                if (n.stateDesc.isNotBlank()) {
                    val safeState = PiiRedactor.escapeUntrustedDelimiters(
                        PiiRedactor.stripInvisibleChars(n.stateDesc),
                    ).take(32)
                    append(" state=\"").append(safeState).append('"')
                }
                if (n.windowLayer > 0 || !n.windowType.equals("APPLICATION", ignoreCase = true)) {
                    append(" [").append(n.windowType).append(":L").append(n.windowLayer).append(']')
                }
                append('\n')
            }
        }
    }

    private fun selectWithPriorityBudget(
        nodes: List<UiNode>,
        screenWidth: Int,
        screenHeight: Int,
        maxInteractive: Int,
        maxContext: Int,
        reassignSequentialIds: Boolean,
    ): List<UiNode> {
        val interactiveCap = maxInteractive.coerceAtLeast(0)
        val contextCap = maxContext.coerceAtLeast(0)

        val (interactiveAll, contextAll) = nodes.partition { isInteractiveUiNode(it) }

        val keptInteractive = if (interactiveAll.size <= interactiveCap) {
            interactiveAll
        } else {
            val ranked = interactiveAll.sortedWith(
                compareByDescending<UiNode> { it.windowLayer }
                    .thenByDescending { interactivePriorityScore(it, screenWidth, screenHeight) }
                    .thenBy { it.bounds.top }
                    .thenBy { it.bounds.left },
            )
            ranked.take(interactiveCap)
        }

        val keptContext = if (contextAll.size <= contextCap) {
            contextAll
        } else {
            val ranked = contextAll.sortedWith(
                compareByDescending<UiNode> { it.windowLayer }
                    .thenByDescending { contextPriorityScore(it, screenHeight) }
                    .thenBy { it.bounds.top }
                    .thenBy { it.bounds.left },
            )
            ranked.take(contextCap)
        }

        // Preserve top-layer-first, then natural top-to-bottom reading order.
        val combined = (keptInteractive + keptContext).sortedWith(
            compareByDescending<UiNode> { it.windowLayer }
                .thenBy { it.bounds.top }
                .thenBy { it.bounds.left }
                .thenBy { it.id },
        )

        return if (reassignSequentialIds) {
            combined.mapIndexed { idx, node -> node.copy(id = idx + 1) }
        } else {
            combined
        }
    }

    private fun interactivePriorityScore(node: UiNode, screenWidth: Int, screenHeight: Int): Int {
        var score = 0
        if (node.enabled) score += 20
        if (node.focused) score += 35
        if (node.editable) score += 30
        if (node.clickable) score += 25
        if (node.checkable) score += 15
        if (node.scrollable) score += 10
        if (node.text.isNotBlank()) score += 25
        else if (node.contentDesc.isNotBlank()) score += 20
        else if (node.hint.isNotBlank()) score += 15
        if (node.viewId.isNotBlank()) score += 10

        // Protect header and bottom CTA / navigation bar controls against middle-list flooding.
        val normY = (node.bounds.centerY.toDouble() / screenHeight.coerceAtLeast(1))
        if (normY <= 0.14 || normY >= 0.82) {
            score += 40
        }
        // Slight preference for reasonably sized primary controls over tiny decorative icons.
        val areaFrac = (node.bounds.width.toDouble() * node.bounds.height) /
            (screenWidth.toDouble() * screenHeight).coerceAtLeast(1.0)
        if (areaFrac in 0.005..0.25) {
            score += 8
        }
        return score
    }

    private fun contextPriorityScore(node: UiNode, screenHeight: Int): Int {
        var score = 0
        val label = node.displayLabel
        if (label.isNotBlank()) score += 20
        if (node.stateDesc.isNotBlank()) score += 15
        if (label.length in 3..80) score += 10
        if (CURRENCY_OR_ALERT_REGEX.containsMatchIn(label)) score += 35
        val normY = (node.bounds.centerY.toDouble() / screenHeight.coerceAtLeast(1))
        if (normY <= 0.18 || normY >= 0.82) score += 25
        return score
    }

    private fun findNestedInteractive(
        node: RawUiNode,
        depth: Int,
        out: MutableList<RawUiNode>,
        visited: MutableSet<Long>,
    ) {
        if (depth > maxDepth) return
        if (!node.visibleToUser) return
        if (!visited.add(node.identityHash)) return
        for (child in node.children) {
            if (!child.visibleToUser) continue
            if (isInteractiveRaw(child) || child.isPassword || child.isSensitive) {
                out.add(child)
            } else {
                findNestedInteractive(child, depth + 1, out, visited)
            }
        }
    }

    private fun isInteractiveRaw(node: RawUiNode): Boolean =
        node.clickable || node.editable || node.scrollable || node.checkable

    private fun isInteractiveUiNode(node: UiNode): Boolean =
        node.clickable || node.editable || node.scrollable || node.checkable

    companion object {
        const val MAX_DEPTH = 128
        const val DEFAULT_MAX_INTERACTIVE = 72
        const val DEFAULT_MAX_CONTEXT = 24
        const val NORMALIZED_MAX = 999

        private val CURRENCY_OR_ALERT_REGEX = Regex(
            "(?:[$€£₹¥]|\\b(?:total|error|warning|confirm|allow|deny|otp|code|balance|price)\\b)",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Clips [rect] to `[0..screenWidth] x [0..screenHeight]`, returning `null` if zero-area or off-screen.
         */
        fun clipToViewport(rect: UiRect, screenWidth: Int, screenHeight: Int): UiRect? {
            if (screenWidth <= 0 || screenHeight <= 0) return null
            if (rect.width <= 0 || rect.height <= 0) return null
            if (rect.right <= 0 || rect.bottom <= 0 || rect.left >= screenWidth || rect.top >= screenHeight) {
                return null
            }
            val left = rect.left.coerceIn(0, screenWidth)
            val top = rect.top.coerceIn(0, screenHeight)
            val right = rect.right.coerceIn(0, screenWidth)
            val bottom = rect.bottom.coerceIn(0, screenHeight)
            if (right <= left || bottom <= top) return null
            return UiRect(left, top, right, bottom)
        }

        /**
         * Converts pixel bounds into unified `0..999` normalized coordinates.
         */
        fun toNormalizedRect(rect: UiRect, screenWidth: Int, screenHeight: Int): UiRect {
            val safeW = screenWidth.coerceAtLeast(1).toDouble()
            val safeH = screenHeight.coerceAtLeast(1).toDouble()
            val nl = ((rect.left / safeW) * NORMALIZED_MAX).roundToInt().coerceIn(0, NORMALIZED_MAX)
            val nt = ((rect.top / safeH) * NORMALIZED_MAX).roundToInt().coerceIn(0, NORMALIZED_MAX)
            val nr = ((rect.right / safeW) * NORMALIZED_MAX).roundToInt().coerceIn(nl, NORMALIZED_MAX)
            val nb = ((rect.bottom / safeH) * NORMALIZED_MAX).roundToInt().coerceIn(nt, NORMALIZED_MAX)
            return UiRect(nl, nt, nr, nb)
        }

        fun toNormalizedPoint(x: Int, y: Int, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
            val safeW = screenWidth.coerceAtLeast(1).toDouble()
            val safeH = screenHeight.coerceAtLeast(1).toDouble()
            val nx = ((x / safeW) * NORMALIZED_MAX).roundToInt().coerceIn(0, NORMALIZED_MAX)
            val ny = ((y / safeH) * NORMALIZED_MAX).roundToInt().coerceIn(0, NORMALIZED_MAX)
            return nx to ny
        }

        fun fromNormalizedPoint(nx: Int, ny: Int, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
            if (screenWidth <= 0 || screenHeight <= 0) return 0 to 0
            val px = ((nx.coerceIn(0, NORMALIZED_MAX) / NORMALIZED_MAX.toDouble()) * screenWidth.toDouble())
                .roundToInt()
                .coerceIn(0, screenWidth)
            val py = ((ny.coerceIn(0, NORMALIZED_MAX) / NORMALIZED_MAX.toDouble()) * screenHeight.toDouble())
                .roundToInt()
                .coerceIn(0, screenHeight)
            return px to py
        }

        /**
         * Generates a deterministic short UID resilient to minor pixel jitter.
         */
        fun computeStableUid(
            packageName: String,
            windowType: String,
            windowLayer: Int,
            viewId: String,
            className: String,
            label: String,
            normalizedBounds: UiRect,
        ): String {
            var h = -3750763034362895579L // FNV-1a 64-bit
            fun mix(v: Long) {
                h = (h xor v) * 1099511628211L
            }
            fun mixStr(s: String) {
                for (ch in s) mix(ch.code.toLong())
                mix(0xFFL)
            }
            mixStr(packageName.lowercase(Locale.ROOT))
            mixStr(windowType.uppercase(Locale.ROOT))
            mix(windowLayer.toLong())
            mixStr(viewId.substringAfterLast('/'))
            mixStr(className.substringAfterLast('.'))
            mixStr(label.trim().lowercase(Locale.ROOT).take(48))
            // Quantize normalized center into 25-unit buckets so small layout drift preserves UID.
            mix((normalizedBounds.centerX / 25).toLong())
            mix((normalizedBounds.centerY / 25).toLong())
            return "u_${java.lang.Long.toUnsignedString(h, 16).padStart(16, '0').take(12)}"
        }
    }
}
