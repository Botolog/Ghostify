package xyz.botolog.ghostify.ui.player

import kotlin.math.abs

/**
 * The direction a horizontal cover swipe resolves to.
 *
 * The sign is expressed in terms of the *queue*: dragging the current cover left reveals
 * the next track on the right, so a leftward swipe is [NEXT]; dragging right reveals the
 * previous track on the left, so a rightward swipe is [PREVIOUS].
 */
internal enum class CoverSwipeDirection {
    PREVIOUS,
    NEXT,
}

/** Fraction of the cover width a drag must cover to settle on the neighbouring track. */
internal const val COVER_SWIPE_DISTANCE_FRACTION = 0.25f

/** Horizontal fling speed (px/s) above which a drag commits regardless of distance. */
internal const val COVER_SWIPE_VELOCITY_THRESHOLD_PX_PER_SEC = 800f

/**
 * Keeps a horizontal cover drag inside the neighbours that actually exist.
 *
 * [pageSpacingPx] is the empty gap between two cover pages, so the drag travels one full
 * stride (cover width plus gap) before the neighbouring cover is centered.
 *
 * Dragging right (positive offset) can only reveal the previous track, and dragging left
 * (negative offset) can only reveal the next track, so a missing neighbour clamps the
 * matching side to zero and the cover simply refuses to leave the screen in that
 * direction.
 */
internal fun clampCoverDragOffset(
    offsetX: Float,
    viewportWidthPx: Int,
    hasPrevious: Boolean,
    hasNext: Boolean,
    pageSpacingPx: Int = 0,
): Float {
    if (viewportWidthPx <= 0) return 0f
    val stride = viewportWidthPx.toFloat() + pageSpacingPx.coerceAtLeast(0)
    val minOffset = if (hasNext) -stride else 0f
    val maxOffset = if (hasPrevious) stride else 0f
    return offsetX.coerceIn(minOffset, maxOffset)
}

/**
 * What a released horizontal cover drag should do: slide to [CoverSwipeDirection.NEXT] or
 * [CoverSwipeDirection.PREVIOUS], or return `null` to snap the current cover back.
 *
 * A release commits when the drag has travelled at least [COVER_SWIPE_DISTANCE_FRACTION]
 * of the cover width, or when it ends with a fling of at least
 * [COVER_SWIPE_VELOCITY_THRESHOLD_PX_PER_SEC] in the same direction as the drag. A fling
 * against the drag direction is read as the user pulling the cover back, so it never
 * switches tracks in the opposite direction.
 */
internal fun coverSwipeTarget(
    offsetX: Float,
    velocityX: Float,
    viewportWidthPx: Int,
): CoverSwipeDirection? {
    if (viewportWidthPx <= 0) return null
    if (offsetX == 0f) return null
    val direction = if (offsetX < 0f) CoverSwipeDirection.NEXT else CoverSwipeDirection.PREVIOUS
    val width = viewportWidthPx.toFloat()
    val farEnough = abs(offsetX) >= width * COVER_SWIPE_DISTANCE_FRACTION
    val flungSameWay = abs(velocityX) >= COVER_SWIPE_VELOCITY_THRESHOLD_PX_PER_SEC &&
        (velocityX < 0f) == (offsetX < 0f)
    return if (farEnough || flungSameWay) direction else null
}
