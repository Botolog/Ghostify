package xyz.botolog.ghostify.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure rules for the rolling cover-art window: how far a drag may travel given the
 * available queue neighbours, and when a release commits to the next/previous track
 * instead of snapping back.
 */
class CoverSwipeMathTest {

    // ── Drag clamping ──────────────────────────────────────────────────────

    @Test
    fun draggingLeftIsClampedToTheCoverWidthWhenANextTrackExists() {
        assertEquals(-1000f, clampCoverDragOffset(-1500f, 1000, hasPrevious = false, hasNext = true))
    }

    @Test
    fun draggingRightIsClampedToTheCoverWidthWhenAPreviousTrackExists() {
        assertEquals(1000f, clampCoverDragOffset(1500f, 1000, hasPrevious = true, hasNext = false))
    }

    @Test
    fun aMissingNextTrackRefusesALeftwardDrag() {
        assertEquals(0f, clampCoverDragOffset(-250f, 1000, hasPrevious = true, hasNext = false))
    }

    @Test
    fun aMissingPreviousTrackRefusesARightwardDrag() {
        assertEquals(0f, clampCoverDragOffset(250f, 1000, hasPrevious = false, hasNext = true))
    }

    @Test
    fun aZeroWidthViewportNeverMovesTheCover() {
        assertEquals(0f, clampCoverDragOffset(-250f, 0, hasPrevious = true, hasNext = true))
    }

    @Test
    fun anUnmeasuredDragInsideTheBoundsPassesThrough() {
        assertEquals(-300f, clampCoverDragOffset(-300f, 1000, hasPrevious = true, hasNext = true))
    }

    @Test
    fun pageSpacingExtendsTheDragRangeToOneFullStride() {
        assertEquals(-1060f, clampCoverDragOffset(-1500f, 1000, hasPrevious = false, hasNext = true, pageSpacingPx = 60))
        assertEquals(1060f, clampCoverDragOffset(1500f, 1000, hasPrevious = true, hasNext = false, pageSpacingPx = 60))
        assertEquals(-500f, clampCoverDragOffset(-500f, 1000, hasPrevious = true, hasNext = true, pageSpacingPx = 60))
    }

    // ── Release decision ───────────────────────────────────────────────────

    @Test
    fun aShortSlowDragSnapsBack() {
        assertNull(coverSwipeTarget(offsetX = -100f, velocityX = 0f, viewportWidthPx = 1000))
    }

    @Test
    fun draggingFarEnoughLeftCommitsToNext() {
        assertEquals(
            CoverSwipeDirection.NEXT,
            coverSwipeTarget(offsetX = -300f, velocityX = 0f, viewportWidthPx = 1000),
        )
    }

    @Test
    fun draggingFarEnoughRightCommitsToPrevious() {
        assertEquals(
            CoverSwipeDirection.PREVIOUS,
            coverSwipeTarget(offsetX = 300f, velocityX = 0f, viewportWidthPx = 1000),
        )
    }

    @Test
    fun aFastLeftFlingCommitsToNextEvenOverAShortDistance() {
        assertEquals(
            CoverSwipeDirection.NEXT,
            coverSwipeTarget(offsetX = -40f, velocityX = -1200f, viewportWidthPx = 1000),
        )
    }

    @Test
    fun aFastRightFlingCommitsToPreviousEvenOverAShortDistance() {
        assertEquals(
            CoverSwipeDirection.PREVIOUS,
            coverSwipeTarget(offsetX = 40f, velocityX = 1200f, viewportWidthPx = 1000),
        )
    }

    @Test
    fun aFlingAgainstTheDragNeverSwitchesInTheOppositeDirection() {
        assertNull(coverSwipeTarget(offsetX = -100f, velocityX = 1500f, viewportWidthPx = 1000))
    }

    @Test
    fun aVelocityJustUnderTheThresholdSnapsBackWhenTheDistanceIsShort() {
        assertNull(
            coverSwipeTarget(
                offsetX = -100f,
                velocityX = -(COVER_SWIPE_VELOCITY_THRESHOLD_PX_PER_SEC - 1f),
                viewportWidthPx = 1000,
            ),
        )
    }

    @Test
    fun anUnmovedCoverNeverCommits() {
        assertNull(coverSwipeTarget(offsetX = 0f, velocityX = -5000f, viewportWidthPx = 1000))
    }

    @Test
    fun anUnmeasuredViewportNeverCommits() {
        assertNull(coverSwipeTarget(offsetX = -300f, velocityX = -2000f, viewportWidthPx = 0))
    }

    @Test
    fun theDistanceThresholdIsAQuarterOfTheCover() {
        assertEquals(0.25f, COVER_SWIPE_DISTANCE_FRACTION)
        assertNull(coverSwipeTarget(offsetX = -249f, velocityX = 0f, viewportWidthPx = 1000))
        assertEquals(
            CoverSwipeDirection.NEXT,
            coverSwipeTarget(offsetX = -250f, velocityX = 0f, viewportWidthPx = 1000),
        )
    }
}
