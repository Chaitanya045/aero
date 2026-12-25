package com.skydive.mobile.core.state

import com.skydive.mobile.core.model.ScreenSnapshot
import com.skydive.mobile.core.model.UiNode
import com.skydive.mobile.core.model.UiRect
import com.skydive.mobile.core.perception.AccessibilityTraversalGuard
import java.util.Locale
import kotlin.math.hypot

/**
 * Specification describing an intended UI target for live-tree snapping.
 */
data class TargetSpec(
    val nodeId: Int? = null,
    val uid: String? = null,
    val viewId: String? = null,
    val label: String? = null,
    val normX: Int? = null,
    val normY: Int? = null,
)

enum class TargetMatchStrategy {
    UID,
    NODE_ID,
    VIEW_ID_AND_TEXT,
    VIEW_ID,
    EXACT_LABEL,
    NEAREST_INTERACTIVE,
}

data class ResolvedTarget(
    val node: UiNode,
    val strategy: TargetMatchStrategy,
    val pixelCenterX: Int,
    val pixelCenterY: Int,
    val normCenterX: Int,
    val normCenterY: Int,
    val distanceNorm: Double,
)

/**
 * Live-tree target snapping resolver:
 * 1. Exact `uid`
 * 2. `viewId + text/desc/hint`
 * 3. `viewId`
 * 4. Exact `text` / `contentDesc` / `hint`
 * 5. Nearest interactive node within normalized `0..999` distance tolerance
 *
 * Repairs VLM coordinate drift, center-as-top-left errors, and shifted layouts cleanly.
 */
class TargetResolver {

    fun resolve(
        snapshot: ScreenSnapshot,
        spec: TargetSpec,
        maxNormDistance: Double = DEFAULT_MAX_NORM_DISTANCE,
    ): ResolvedTarget? {
        if (snapshot.nodes.isEmpty()) return null
        val safeW = snapshot.screenWidth.coerceAtLeast(1)
        val safeH = snapshot.screenHeight.coerceAtLeast(1)

        // Sort higher-layer windows first so dialogs/popups win ties over underlying app views.
        val prioritized = snapshot.nodes.sortedWith(
            compareByDescending<UiNode> { it.windowLayer }
                .thenByDescending { if (isInteractive(it)) 1 else 0 }
                .thenByDescending { if (it.enabled) 1 else 0 },
        )

        // 1. Exact UID match.
        val wantUid = spec.uid?.trim().orEmpty()
        if (wantUid.isNotEmpty()) {
            prioritized.firstOrNull { it.uid == wantUid }?.let { node ->
                return buildResolved(node, TargetMatchStrategy.UID, safeW, safeH, spec)
            }
        }

        // 2. Exact nodeId match.
        val wantNodeId = spec.nodeId
        if (wantNodeId != null) {
            prioritized.firstOrNull { it.id == wantNodeId }?.let { node ->
                return buildResolved(node, TargetMatchStrategy.NODE_ID, safeW, safeH, spec)
            }
        }

        val wantViewId = spec.viewId?.trim().orEmpty()
        val wantLabel = spec.label?.trim().orEmpty()

        // 2. viewId + text/desc/hint match.
        if (wantViewId.isNotEmpty() && wantLabel.isNotEmpty()) {
            prioritized.firstOrNull { node ->
                matchesViewId(node.viewId, wantViewId) && matchesExactLabel(node, wantLabel)
            }?.let { node ->
                return buildResolved(node, TargetMatchStrategy.VIEW_ID_AND_TEXT, safeW, safeH, spec)
            }
        }

        // 3. viewId match.
        if (wantViewId.isNotEmpty()) {
            val viewMatches = prioritized.filter { matchesViewId(it.viewId, wantViewId) }
            if (viewMatches.isNotEmpty()) {
                val chosen = pickClosestIfCoordsGiven(viewMatches, spec, safeW, safeH)
                return buildResolved(chosen, TargetMatchStrategy.VIEW_ID, safeW, safeH, spec)
            }
        }

        // 4. Exact text / contentDesc / hint match.
        if (wantLabel.isNotEmpty()) {
            val exactMatches = prioritized.filter { matchesExactLabel(it, wantLabel) }
            if (exactMatches.isNotEmpty()) {
                val chosen = pickClosestIfCoordsGiven(exactMatches, spec, safeW, safeH)
                return buildResolved(chosen, TargetMatchStrategy.EXACT_LABEL, safeW, safeH, spec)
            }
        }

        // 5. Nearest interactive node within normalized distance tolerance.
        val nx = spec.normX
        val ny = spec.normY
        if (nx != null && ny != null) {
            val interactives = prioritized.filter { isInteractive(it) && it.enabled }
                .ifEmpty { prioritized.filter { isInteractive(it) } }

            var bestNode: UiNode? = null
            var bestEdgeDist = Double.MAX_VALUE
            var bestCenterDist = Double.MAX_VALUE
            var bestLayer = Int.MIN_VALUE

            for (node in interactives) {
                val normRect = AccessibilityTraversalGuard.toNormalizedRect(node.bounds, safeW, safeH)
                val edgeDist = pointToRectDistance(nx, ny, normRect)
                val centerDist = hypot(
                    (nx - normRect.centerX).toDouble(),
                    (ny - normRect.centerY).toDouble(),
                )
                val effectiveDist = if (edgeDist == 0.0) 0.0 else edgeDist
                if (effectiveDist <= maxNormDistance) {
                    val isBetter = when {
                        bestNode == null -> true
                        node.windowLayer > bestLayer -> effectiveDist <= bestEdgeDist + 20.0
                        node.windowLayer < bestLayer -> bestEdgeDist > 0.0 && effectiveDist + 20.0 < bestEdgeDist
                        effectiveDist < bestEdgeDist - 1e-6 -> true
                        kotlin.math.abs(effectiveDist - bestEdgeDist) <= 1e-6 && centerDist < bestCenterDist -> true
                        else -> false
                    }
                    if (isBetter) {
                        bestNode = node
                        bestEdgeDist = effectiveDist
                        bestCenterDist = centerDist
                        bestLayer = node.windowLayer
                    }
                }
            }

            if (bestNode != null) {
                return buildResolved(
                    node = bestNode,
                    strategy = TargetMatchStrategy.NEAREST_INTERACTIVE,
                    screenWidth = safeW,
                    screenHeight = safeH,
                    spec = spec,
                    overrideDistance = bestEdgeDist,
                )
            }
        }

        return null
    }

    private fun buildResolved(
        node: UiNode,
        strategy: TargetMatchStrategy,
        screenWidth: Int,
        screenHeight: Int,
        spec: TargetSpec,
        overrideDistance: Double? = null,
    ): ResolvedTarget {
        val normRect = AccessibilityTraversalGuard.toNormalizedRect(node.bounds, screenWidth, screenHeight)
        val dist = overrideDistance ?: if (spec.normX != null && spec.normY != null) {
            hypot(
                (spec.normX - normRect.centerX).toDouble(),
                (spec.normY - normRect.centerY).toDouble(),
            )
        } else {
            0.0
        }
        return ResolvedTarget(
            node = node,
            strategy = strategy,
            pixelCenterX = node.bounds.centerX,
            pixelCenterY = node.bounds.centerY,
            normCenterX = normRect.centerX,
            normCenterY = normRect.centerY,
            distanceNorm = dist,
        )
    }

    private fun pickClosestIfCoordsGiven(
        candidates: List<UiNode>,
        spec: TargetSpec,
        screenWidth: Int,
        screenHeight: Int,
    ): UiNode {
        if (candidates.size == 1 || spec.normX == null || spec.normY == null) {
            return candidates.first()
        }
        val topLayer = candidates.maxOf { it.windowLayer }
        val topLayerCandidates = candidates.filter { it.windowLayer == topLayer }
        return topLayerCandidates.minBy { node ->
            val normRect = AccessibilityTraversalGuard.toNormalizedRect(node.bounds, screenWidth, screenHeight)
            hypot(
                (spec.normX - normRect.centerX).toDouble(),
                (spec.normY - normRect.centerY).toDouble(),
            )
        }
    }

    private fun matchesViewId(nodeViewId: String, targetViewId: String): Boolean {
        if (nodeViewId.isBlank()) return false
        val nodeClean = nodeViewId.trim().lowercase(Locale.ROOT)
        val targetClean = targetViewId.trim().lowercase(Locale.ROOT)
        if (nodeClean == targetClean) return true
        return nodeClean.substringAfterLast('/') == targetClean.substringAfterLast('/')
    }

    private fun matchesExactLabel(node: UiNode, label: String): Boolean {
        val target = label.trim().lowercase(Locale.ROOT)
        return node.text.trim().lowercase(Locale.ROOT) == target ||
            node.contentDesc.trim().lowercase(Locale.ROOT) == target ||
            node.hint.trim().lowercase(Locale.ROOT) == target ||
            node.displayLabel.trim().lowercase(Locale.ROOT) == target
    }

    private fun isInteractive(node: UiNode): Boolean =
        node.clickable || node.editable || node.scrollable || node.checkable

    private fun pointToRectDistance(px: Int, py: Int, rect: UiRect): Double {
        val dx = when {
            px < rect.left -> rect.left - px
            px > rect.right -> px - rect.right
            else -> 0
        }
        val dy = when {
            py < rect.top -> rect.top - py
            py > rect.bottom -> py - rect.bottom
            else -> 0
        }
        return hypot(dx.toDouble(), dy.toDouble())
    }

    companion object {
        const val DEFAULT_MAX_NORM_DISTANCE = 120.0
    }
}

/**
 * Reason why a guarded micro-batch must immediately abort before executing the next action (`H01` fix).
 */
sealed interface BatchAbortReason {
    val message: String

    data class PackageChanged(
        val expectedPackage: String,
        val actualPackage: String,
    ) : BatchAbortReason {
        override val message: String =
            "Foreground package changed mid-batch from '$expectedPackage' to '$actualPackage'."
    }

    data class HigherLayerPopupInserted(
        val previousMaxLayer: Int,
        val newMaxLayer: Int,
        val newSystemDialogDetected: Boolean,
    ) : BatchAbortReason {
        override val message: String =
            "Surprise higher-layer popup or system dialog appeared mid-batch (layer $previousMaxLayer -> $newMaxLayer)."
    }

    data class TargetUidMissing(
        val expectedUid: String,
    ) : BatchAbortReason {
        override val message: String =
            "Expected target node '$expectedUid' disappeared mid-batch."
    }

    data class TargetMovedSignificantly(
        val expectedUid: String,
        val shiftNorm: Double,
    ) : BatchAbortReason {
        override val message: String =
            "Expected target node '$expectedUid' shifted by ${shiftNorm.toInt()} normalized units mid-batch."
    }
}

/**
 * Mid-batch safety guard that verifies window/package/target continuity between micro-batch steps,
 * preventing actions from typing or tapping into a surprise popup (`H01`).
 */
object MidBatchGuard {

    const val DEFAULT_MAX_SHIFT_NORM = 150.0

    fun shouldAbortBatch(
        before: ScreenSnapshot,
        after: ScreenSnapshot,
        expectedTargetUid: String?,
        expectedPackage: String,
        maxAllowedShiftNorm: Double = DEFAULT_MAX_SHIFT_NORM,
    ): BatchAbortReason? {
        // 1. Package switch guard.
        if (expectedPackage.isNotBlank() &&
            !after.packageName.equals(expectedPackage, ignoreCase = true)
        ) {
            return BatchAbortReason.PackageChanged(
                expectedPackage = expectedPackage,
                actualPackage = after.packageName,
            )
        }

        // 2. Higher-layer popup or newly inserted SYSTEM dialog guard.
        val beforeMaxLayer = before.nodes.maxOfOrNull { it.windowLayer } ?: 0
        val afterMaxLayer = after.nodes.maxOfOrNull { it.windowLayer } ?: 0
        val beforeHasSystem = before.nodes.any { it.windowType.equals("SYSTEM", ignoreCase = true) }
        val afterHasSystem = after.nodes.any { it.windowType.equals("SYSTEM", ignoreCase = true) }

        if (afterMaxLayer > beforeMaxLayer || (!beforeHasSystem && afterHasSystem)) {
            return BatchAbortReason.HigherLayerPopupInserted(
                previousMaxLayer = beforeMaxLayer,
                newMaxLayer = afterMaxLayer,
                newSystemDialogDetected = !beforeHasSystem && afterHasSystem,
            )
        }

        // 3. Target UID continuity and displacement guard.
        if (!expectedTargetUid.isNullOrBlank()) {
            val afterNode = after.nodes.firstOrNull { it.uid == expectedTargetUid }
                ?: return BatchAbortReason.TargetUidMissing(expectedTargetUid)

            val beforeNode = before.nodes.firstOrNull { it.uid == expectedTargetUid }
            if (beforeNode != null) {
                val bNorm = AccessibilityTraversalGuard.toNormalizedRect(
                    beforeNode.bounds,
                    before.screenWidth.coerceAtLeast(1),
                    before.screenHeight.coerceAtLeast(1),
                )
                val aNorm = AccessibilityTraversalGuard.toNormalizedRect(
                    afterNode.bounds,
                    after.screenWidth.coerceAtLeast(1),
                    after.screenHeight.coerceAtLeast(1),
                )
                val shift = hypot(
                    (aNorm.centerX - bNorm.centerX).toDouble(),
                    (aNorm.centerY - bNorm.centerY).toDouble(),
                )
                if (shift > maxAllowedShiftNorm) {
                    return BatchAbortReason.TargetMovedSignificantly(
                        expectedUid = expectedTargetUid,
                        shiftNorm = shift,
                    )
                }
            }
        }

        return null
    }
}
