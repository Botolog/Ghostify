@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.botolog.ghostify.ui.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.lerp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import android.content.res.Configuration
import android.widget.Toast
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import xyz.botolog.ghostify.ui.contract.PlayerContract
import xyz.botolog.ghostify.ui.contract.PlayerContract.PlayerUiState
import xyz.botolog.ghostify.ui.contract.PlayerContract.SongMetadataUpdateResult
import xyz.botolog.ghostify.ui.model.FullPlayerLayout
import xyz.botolog.ghostify.ui.model.NowPlaying
import xyz.botolog.ghostify.ui.util.DurationFormat
import xyz.botolog.ghostify.ui.util.coverImageModel

// ── Dimensions ────────────────────────────────────────────────────────
private val ARTWORK_HEIGHT = 280.dp
private val HORIZONTAL_PADDING = 24.dp
private val PLAY_BUTTON_SIZE = 64.dp
private val PLAY_ICON_SIZE = 40.dp
private val TRANSPORT_ICON_SIZE = 32.dp
private val SLIDER_MIN_TRACK_HEIGHT = 16.dp

// ── Landscape Dimensions ──────────────────────────────────────────────
private val LANDSCAPE_ARTWORK_MAX_WIDTH = 400.dp
private val LANDSCAPE_LEFT_PANEL_MAX_WIDTH = 480.dp
private val LANDSCAPE_TOP_BAR_ICON_SIZE = 22.dp

// ── Super Compact Overlay Dimensions ────────────────────────────────────
private const val SUPER_COMPACT_SCRIM_ALPHA = 0.6f
private const val SUPER_COMPACT_SEEK_INACTIVE_ALPHA = 0.4f
private val SUPER_COMPACT_CONTROL_SPACING = 16.dp
private val SUPER_COMPACT_SEEK_BOTTOM_SPACING = 24.dp
private val SUPER_COMPACT_SEEK_PADDING = 24.dp
private val SUPER_COMPACT_TRANSPORT_PADDING = 32.dp

// ── Compact (controls on cover art) Dimensions ────────────────────────
private const val COMPACT_PLAY_BUTTON_COVER_RATIO = 0.26f
private const val COMPACT_PLAY_ICON_COVER_RATIO = 0.625f
private const val COMPACT_TRANSPORT_ICON_COVER_RATIO = 0.13f
private const val COMPACT_EDGE_INSET_COVER_RATIO = 0.05f
private const val COMPACT_TRANSPORT_GAP_COVER_RATIO = 0.06f
private const val COMPACT_SCRIM_ALPHA = 0.5f
private val COMPACT_PLAY_BUTTON_MIN = 40.dp
private val COMPACT_PLAY_BUTTON_MAX = PLAY_BUTTON_SIZE
private val COMPACT_TRANSPORT_ICON_MIN = 24.dp
private val COMPACT_TRANSPORT_ICON_MAX = TRANSPORT_ICON_SIZE
private val COMPACT_TRANSPORT_GAP_MIN = 12.dp
private val COMPACT_TRANSPORT_GAP_MAX = 32.dp
private val COMPACT_SEEK_MAX_HORIZONTAL_PADDING = 20.dp
private val COMPACT_SEEK_MAX_BOTTOM_PADDING = 12.dp
private val COMPACT_LYRICS_TOP_SPACING = 12.dp

// ── Compact Overlay Interaction ─────────────────────────────────────────

/** Milliseconds a visible Compact playback overlay stays up before it fades out on its own. */
internal const val COMPACT_OVERLAY_AUTO_HIDE_MS = 5_000L

/**
 * Milliseconds a cover tap waits for a second tap before it is read as a single tap: long
 * enough for a deliberate double tap, short enough that a single tap still feels immediate.
 */
internal const val COMPACT_DOUBLE_TAP_WINDOW_MS = 250L

/** Milliseconds the Compact overlay takes to fade in and out. */
internal const val COMPACT_OVERLAY_FADE_MS = 200

/**
 * Everything the Compact playback overlay reacts to. The overlay is transient UI, so these are
 * the only inputs that can change it — nothing here is persisted anywhere.
 */
internal enum class CompactOverlayEvent {
    /** A single tap on the cover art: shows the hidden overlay, hides a visible one. */
    COVER_TAP,

    /** A press of one of the overlay's own controls: play/pause, previous, next or the seek bar. */
    CONTROL_INTERACTION,

    /** The auto-hide delay ran out with nobody touching the overlay. */
    AUTO_HIDE_ELAPSED,
}

/**
 * The Compact playback overlay's state, as a value.
 *
 * @property visible whether the overlay is currently shown. It starts hidden, so opening the
 * Compact screen never greets the user with controls they did not ask for.
 * @property autoHideToken bumped by every interaction that restarts the auto-hide delay. It is
 * the key the countdown effect watches, so a press can reset the timer without a second timer
 * having to be started, stopped and cancelled.
 */
internal data class CompactOverlay(
    val visible: Boolean = false,
    val autoHideToken: Int = 0,
) {
    /**
     * The overlay after [event]. A cover tap always toggles and always restarts the countdown;
     * a control press only restarts it while the overlay is up, and the elapsed countdown only
     * hides an overlay that is actually visible, so a countdown that lands on a hidden overlay
     * is a no-op rather than a toggle.
     */
    fun reduce(event: CompactOverlayEvent): CompactOverlay = when (event) {
        CompactOverlayEvent.COVER_TAP -> copy(
            visible = !visible,
            autoHideToken = autoHideToken + 1,
        )

        CompactOverlayEvent.CONTROL_INTERACTION ->
            if (visible) copy(autoHideToken = autoHideToken + 1) else this

        CompactOverlayEvent.AUTO_HIDE_ELAPSED ->
            if (visible) copy(visible = false) else this
    }

    companion object {
        /** The overlay as the Compact screen opens it: hidden, with no countdown running. */
        fun hidden(): CompactOverlay = CompactOverlay()
    }
}

/** What a settled cover-art tap does. */
internal enum class CoverTapAction {
    /** A single tap: show or hide the playback overlay. */
    TOGGLE_OVERLAY,

    /** A double tap: pause or resume playback, leaving the overlay exactly as it was. */
    TOGGLE_PLAYBACK,
}

/**
 * What the cover's tap handler does once its taps have been told apart. A double tap resolves to
 * playback only, so it can never also toggle the overlay — the two gestures stay independent,
 * and the single tap that was still waiting is discarded rather than fired late.
 */
internal fun coverTapAction(isDoubleTap: Boolean): CoverTapAction =
    if (isDoubleTap) CoverTapAction.TOGGLE_PLAYBACK else CoverTapAction.TOGGLE_OVERLAY

// ── Normal (portrait) Lyrics Spacing ─────────────────────────────────
private val NORMAL_TRANSPORT_UP_OFFSET = 12.dp
private val NORMAL_LYRICS_BOTTOM_SPACING = 12.dp

// ── Lyrics Autoscroll ────────────────────────────────────────────────
private const val FULL_LYRICS_ACTIVE_LINE_OFFSET_PX = -200
private const val MINI_LYRICS_ACTIVE_LINE_OFFSET_PX = -100

/** How many times one autoscroll may re-measure its destination before it settles for. */
internal const val LYRICS_SCROLL_MAX_AIMS = 5
private const val LYRICS_SCROLL_MS_PER_100PX = 90
private const val LYRICS_SCROLL_MIN_DURATION_MS = 90
private const val LYRICS_SCROLL_MAX_DURATION_MS = 420

// ── Full Lyrics Active Line Emphasis ─────────────────────────────────
private const val LYRICS_EMPHASIS_ANIMATION_MS = 220
private const val LYRICS_IDLE_FONT_SIZE_SP = 18f
private const val LYRICS_ACTIVE_FONT_SIZE_SP = 24f
private const val LYRICS_LINE_WRAP_HEADROOM = 0.95f
private const val LYRICS_LINE_HEIGHT_FACTOR = 1.2f
private const val LYRICS_BOLD_SPREAD_FACTOR = 0.02f

/** Minimum horizontal drag distance (px) to count as a swipe. */
private const val SWIPE_THRESHOLD = 50f

// ── LRC helpers ───────────────────────────────────────────────────────

internal fun currentLineIndex(lines: List<LrcLine>, positionMs: Long): Int {
    if (lines.isEmpty()) return -1
    var idx = -1
    for (i in lines.indices) {
        if (lines[i].timeMs <= positionMs) idx = i else break
    }
    return idx
}

internal data class LyricsScrollTarget(val index: Int, val offsetPx: Int)

/** A lyric line as the list has placed it: where its top sits and how tall it turned out. */
internal data class LyricsMeasuredLine(
    val index: Int,
    val offsetInViewportPx: Int,
    val heightPx: Int,
)

/**
 * Autoscroll destination for a lyrics list, or `null` when the list must stay put: an unmeasured
 * viewport has no item offsets to aim at, a negative [currentIndex] means playback is still before
 * the first timestamp, so the list is asked to rest at the very top, and an index outside the list
 * cannot be scrolled to. Otherwise the active line is kept near the top edge, its top edge landing
 * [activeLineOffsetPx] inside the viewport.
 */
internal fun lyricsAutoScrollTarget(
    currentIndex: Int,
    lineCount: Int,
    viewportMeasured: Boolean,
    activeLineOffsetPx: Int = FULL_LYRICS_ACTIVE_LINE_OFFSET_PX,
): LyricsScrollTarget? = when {
    !viewportMeasured -> null
    lineCount <= 0 -> null
    currentIndex < 0 -> LyricsScrollTarget(index = 0, offsetPx = 0)
    currentIndex < lineCount -> LyricsScrollTarget(
        index = currentIndex,
        offsetPx = activeLineOffsetPx,
    )
    else -> null
}

/** The mini box aims the same way as the full list, only closer to the top of its smaller box. */
internal fun miniLyricsAutoScrollTarget(
    currentIndex: Int,
    lineCount: Int,
    viewportMeasured: Boolean,
): LyricsScrollTarget? = lyricsAutoScrollTarget(
    currentIndex = currentIndex,
    lineCount = lineCount,
    viewportMeasured = viewportMeasured,
    activeLineOffsetPx = MINI_LYRICS_ACTIVE_LINE_OFFSET_PX,
)

/**
 * Where the top of [targetIndex] sits in the viewport: the offset the list measured for that line
 * when it has placed it, otherwise the offset carried on from the nearest placed line at the
 * average measured line height, and `null` while the list has placed nothing to measure.
 */
internal fun lyricsLineOffsetInViewportPx(
    targetIndex: Int,
    measuredLines: List<LyricsMeasuredLine>,
): Int? {
    if (measuredLines.isEmpty()) return null
    measuredLines.firstOrNull { line -> line.index == targetIndex }
        ?.let { line -> return line.offsetInViewportPx }
    val measuredHeights = measuredLines.map { line -> line.heightPx }.filter { heightPx -> heightPx > 0 }
    if (measuredHeights.isEmpty()) return null
    val averageHeightPx = measuredHeights.sum() / measuredHeights.size
    val anchor = measuredLines.minByOrNull { line -> abs(line.index - targetIndex) } ?: return null
    return anchor.offsetInViewportPx + (targetIndex - anchor.index) * averageHeightPx
}

/**
 * Pixels the list still has to move to put [target]'s line where its [LyricsScrollTarget.offsetPx]
 * asks for, and zero once the line is there — which is how an autoscroll knows it has landed and
 * needs no corrective scroll for the last pixels. `null` while the list has measured nothing.
 */
internal fun lyricsScrollDeltaPx(
    target: LyricsScrollTarget,
    measuredLines: List<LyricsMeasuredLine>,
): Int? {
    val offsetInViewportPx = lyricsLineOffsetInViewportPx(target.index, measuredLines) ?: return null
    return offsetInViewportPx + target.offsetPx
}

/** A move of this many pixels is given this many milliseconds, so short corrections stay short. */
internal fun lyricsScrollDurationMs(distancePx: Int): Int =
    (LYRICS_SCROLL_MS_PER_100PX * abs(distancePx) / 100f)
        .roundToInt()
        .coerceIn(LYRICS_SCROLL_MIN_DURATION_MS, LYRICS_SCROLL_MAX_DURATION_MS)

private fun LazyListLayoutInfo.measuredLyricsLines(): List<LyricsMeasuredLine> =
    visibleItemsInfo.map { item -> LyricsMeasuredLine(item.index, item.offset, item.size) }

/**
 * Autoscrolls the list onto [target] and leaves it there.
 *
 * Each pass measures the line where the list currently has it and animates exactly the pixel
 * distance that measurement asks for, then waits a frame for the list to re-measure and aim
 * again: a destination the list has not placed yet moves as it places more of itself, and the next
 * pass follows it there. The animation therefore lands on the measured target by itself — measured
 * zero ends it — so no corrective scroll snaps the last pixels of the move, which is exactly what
 * the item-based animation used to do at the end of every scroll. A list that will not move any
 * further has run out of content and is left where it is, and a user drag takes the list over
 * through the scroll mutation, as with any autoscroll.
 */
private suspend fun LazyListState.animateToLyricsTarget(target: LyricsScrollTarget) {
    var measuredLines = layoutInfo.measuredLyricsLines()
    var aimsLeft = LYRICS_SCROLL_MAX_AIMS

    while (aimsLeft-- > 0) {
        val deltaPx = lyricsScrollDeltaPx(target, measuredLines) ?: return
        if (deltaPx == 0) return
        val movedPx = animateScrollBy(
            value = deltaPx.toFloat(),
            animationSpec = tween(
                durationMillis = lyricsScrollDurationMs(deltaPx),
                easing = FastOutSlowInEasing,
            ),
        )
        if (movedPx == 0f) return
        withFrameNanos { }
        if (isScrollInProgress) return
        measuredLines = layoutInfo.measuredLyricsLines()
    }
}

/** Emphasis a line is animated towards: fully emphasised while it is the active one. */
internal fun lyricsEmphasisTarget(isCurrent: Boolean): Float = if (isCurrent) 1f else 0f

internal fun lyricsLineFontSizeSp(emphasis: Float): TextUnit =
    lerp(LYRICS_IDLE_FONT_SIZE_SP.sp, LYRICS_ACTIVE_FONT_SIZE_SP.sp, emphasis.coerceIn(0f, 1f))

internal fun lyricsLineFontWeight(emphasis: Float): FontWeight =
    lerp(FontWeight.Normal, FontWeight.Bold, emphasis.coerceIn(0f, 1f))

internal fun lyricsLineColor(idle: Color, active: Color, emphasis: Float): Color =
    lerp(idle, active, emphasis.coerceIn(0f, 1f))

/**
 * How far a line's text is scaled inside the box the line is measured in: down to the idle size
 * while the line rests, up to the measured size while it is active. The scale is paint only, so the
 * box the line occupies in the list, its tap target and its baseline stay where the measurement
 * put them whatever the emphasis is doing.
 */
internal fun lyricsLineVisualScale(emphasis: Float): Float {
    val idleScale = LYRICS_IDLE_FONT_SIZE_SP / LYRICS_ACTIVE_FONT_SIZE_SP
    return idleScale + emphasis.coerceIn(0f, 1f) * (1f - idleScale)
}

/**
 * Ems that fit on one line of the full lyrics list, i.e. the [availableWidth] measured in the
 * largest font the list ever uses, with a little [LYRICS_LINE_WRAP_HEADROOM] left for the bolder
 * active weight. Font size and budget are both read in dp, so a larger system font shrinks the
 * number of ems per line instead of widening the line past the viewport.
 */
internal fun lyricsLineEmBudget(availableWidth: Dp, fontScale: Float): Float {
    if (!availableWidth.value.isFinite() || !fontScale.isFinite() || fontScale <= 0f) return 0f
    val activeFontSizeDp = LYRICS_ACTIVE_FONT_SIZE_SP * fontScale
    if (activeFontSizeDp <= 0f) return 0f
    return availableWidth.value * LYRICS_LINE_WRAP_HEADROOM / activeFontSizeDp
}

/**
 * Width one line of the full lyrics list may use at [emphasis], or `null` when [availableWidth]
 * is not a real width yet and the caller should fill the available space instead.
 *
 * The width grows with the line's font scale, so a line keeps the same [lyricsLineEmBudget] —
 * and therefore the same line breaks — at every emphasis: emphasising it re-uses the wrapping it
 * already had instead of pushing a word onto a new line, which would change the item's height
 * and shift everything below it.
 */
internal fun lyricsLineWidthDp(availableWidth: Dp, fontScale: Float, emphasis: Float): Dp? {
    if (!availableWidth.value.isFinite() || !fontScale.isFinite() || fontScale <= 0f) return null
    if (availableWidth <= 0.dp) return null
    val fontSizeDp = lyricsLineFontSizeSp(emphasis).value * fontScale
    if (fontSizeDp <= 0f) return null
    val width = (lyricsLineEmBudget(availableWidth, fontScale) * fontSizeDp).dp
    return width.coerceIn(0.dp, availableWidth)
}

// ── Full Player Overlay ───────────────────────────────────────────────

@Composable
fun FullPlayerOverlay(
    contract: PlayerContract,
    visible: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    landscapeControlsSide: String = "left",
    layout: FullPlayerLayout = FullPlayerLayout.NORMAL,
) {
    val state by contract.state.collectAsState()

    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
        exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
        modifier = modifier,
    ) {
        BackHandler { onBack() }

        if (state.empty || state.nowPlaying == null) return@AnimatedVisibility

        var lyricsExpanded by remember { mutableStateOf(false) }
        var lyricsEditing by remember { mutableStateOf(false) }
        var showSongInfo by remember { mutableStateOf(false) }
        var queueEditorOpen by remember { mutableStateOf(false) }
        BackHandler(enabled = queueEditorOpen) { queueEditorOpen = false }
        BackHandler(enabled = lyricsEditing) { lyricsEditing = false }
        BackHandler(enabled = lyricsExpanded && !lyricsEditing) { lyricsExpanded = false }

        if (showSongInfo) {
            SongInfoDialog(
                nowPlaying = state.nowPlaying,
                onDismiss = { showSongInfo = false },
                onSaveMetadata = { songId, title, artists, album, onResult ->
                    contract.updateSongMetadata(songId, title, artists, album, onResult)
                },
            )
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            if (lyricsEditing) {
                LyricsEditView(
                    lyrics = state.lyrics,
                    onBack = { lyricsEditing = false },
                    onSave = { lyrics, edited -> contract.saveLyrics(lyrics, edited) },
                    onRefetch = { provider, onResult -> contract.refetchLyrics(provider, onResult) },
                )
            } else if (lyricsExpanded) {
                LyricsFullScreen(
                    lyrics = state.lyrics,
                    positionMs = state.positionMs,
                    onBack = { lyricsExpanded = false },
                    onRetryLyrics = contract::retryLyrics,
                    onEdit = { lyricsEditing = true },
                    onSeekTo = contract::seekTo,
                    onAlignLyrics = { onResult -> contract.alignLyrics(onResult) },
                )
            } else {
                FullPlayerContent(
                    state = state,
                    contract = contract,
                    onBack = onBack,
                    onLyricsTap = { lyricsExpanded = true },
                    onInfoTap = { showSongInfo = true },
                    onQueueClick = { queueEditorOpen = true },
                    landscapeControlsSide = landscapeControlsSide,
                    layout = layout,
                )
            }
        }

        if (queueEditorOpen) {
            QueueEditorBottomSheet(
                contract = contract,
                onDismiss = { queueEditorOpen = false },
            )
        }
    }
}

// ── Full Player Content ───────────────────────────────────────────────

/**
 * The layout the full player actually renders, derived from the stored setting and the
 * orientation. Presentation only: the setting itself is never rewritten.
 *
 * Landscape has no room for the normal layout's own controls section, so a stored
 * [FullPlayerLayout.NORMAL] is drawn as [FullPlayerLayout.COMPACT] there — the same layout
 * the landscape branch was already able to draw — while [FullPlayerLayout.COMPACT] and
 * [FullPlayerLayout.SUPER_COMPACT] are rendered exactly as stored. Portrait keeps the stored
 * layout unchanged.
 *
 * @param layout the stored full-player layout setting.
 * @param isLandscape whether the player is rendered in landscape.
 * @return the layout to render.
 */
internal fun fullPlayerRenderLayout(
    layout: FullPlayerLayout,
    isLandscape: Boolean,
): FullPlayerLayout =
    if (isLandscape && layout == FullPlayerLayout.NORMAL) FullPlayerLayout.COMPACT else layout

@Composable
private fun FullPlayerContent(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onLyricsTap: () -> Unit,
    onInfoTap: () -> Unit,
    onQueueClick: () -> Unit,
    landscapeControlsSide: String = "left",
    layout: FullPlayerLayout = FullPlayerLayout.NORMAL,
) {
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val renderLayout = fullPlayerRenderLayout(layout, isLandscape)
    val controlsOnCover = renderLayout == FullPlayerLayout.COMPACT

    when (renderLayout) {
        FullPlayerLayout.SUPER_COMPACT -> SuperCompactPlayerContent(
            state = state,
            contract = contract,
            onBack = onBack,
            onLyricsTap = onLyricsTap,
            onInfoTap = onInfoTap,
            onQueueClick = onQueueClick,
        )

        FullPlayerLayout.NORMAL, FullPlayerLayout.COMPACT -> if (isLandscape) {
            LandscapePlayerContent(
                state = state,
                contract = contract,
                onBack = onBack,
                onLyricsTap = onLyricsTap,
                onInfoTap = onInfoTap,
                onQueueClick = onQueueClick,
                controlsSide = landscapeControlsSide,
                controlsOnCover = controlsOnCover,
            )
        } else {
            PortraitPlayerContent(
                state = state,
                contract = contract,
                onBack = onBack,
                onLyricsTap = onLyricsTap,
                onInfoTap = onInfoTap,
                onQueueClick = onQueueClick,
                controlsOnCover = controlsOnCover,
            )
        }
    }
}

// ── Super Compact Player Content (full-bleed cover art overlay) ───────

@Composable
private fun SuperCompactPlayerContent(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onLyricsTap: () -> Unit,
    onInfoTap: () -> Unit,
    onQueueClick: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        val coverQueue = rememberCoverQueue(state)
        SwipeableCoverArt(
            tracks = coverQueue.tracks,
            currentIndex = coverQueue.currentIndex,
            currentFallbackCover = state.nowPlaying?.coverUrl,
            onSwipeLeft = contract::next,
            onSwipeRight = contract::previousTrack,
            onSwipeDown = onBack,
            modifier = Modifier.fillMaxSize(),
            square = false,
            shape = RectangleShape,
        )

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    MaterialTheme.colorScheme.scrim.copy(alpha = SUPER_COMPACT_SCRIM_ALPHA),
                ),
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            SuperCompactTopBar(
                state = state,
                contract = contract,
                onBack = onBack,
                onLyricsTap = onLyricsTap,
                onQueueClick = onQueueClick,
                onInfoTap = onInfoTap,
            )

            Spacer(modifier = Modifier.weight(1f))

            SuperCompactTransportRow(state = state, contract = contract)

            Spacer(modifier = Modifier.height(SUPER_COMPACT_CONTROL_SPACING))

            FullPlayerSeekBar(
                state = state,
                contract = contract,
                horizontalPadding = 0.dp,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color.White.copy(alpha = SUPER_COMPACT_SEEK_INACTIVE_ALPHA),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SUPER_COMPACT_SEEK_PADDING),
            )

            Spacer(modifier = Modifier.height(SUPER_COMPACT_SEEK_BOTTOM_SPACING))
        }
    }
}

/**
 * Top overlay bar of the super-compact player: collapse on the left, lyrics, queue and
 * info on the right. All icons stay white so they read against the cover art.
 */
@Composable
private fun SuperCompactTopBar(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onLyricsTap: () -> Unit,
    onQueueClick: () -> Unit,
    onInfoTap: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = "Collapse player",
                modifier = Modifier.size(32.dp),
                tint = Color.White,
            )
        }
        SleepTimerControl(
            state = state,
            contract = contract,
            idleTint = Color.White,
        )
        Spacer(modifier = Modifier.weight(1f))
        IconButton(onClick = onLyricsTap) {
            Icon(
                imageVector = Icons.Filled.Lyrics,
                contentDescription = "Lyrics",
                modifier = Modifier.size(24.dp),
                tint = Color.White,
            )
        }
        IconButton(onClick = onQueueClick) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                contentDescription = "Queue",
                modifier = Modifier.size(24.dp),
                tint = Color.White,
            )
        }
        IconButton(onClick = onInfoTap) {
            Icon(
                imageVector = Icons.Filled.Info,
                contentDescription = "Song info",
                modifier = Modifier.size(24.dp),
                tint = Color.White,
            )
        }
    }
}

/**
 * Transport controls laid over the cover art: previous on the left, play/pause dead
 * center, next on the right. Buttons keep their default (transparent) container.
 */
@Composable
private fun SuperCompactTransportRow(
    state: PlayerUiState,
    contract: PlayerContract,
) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = SUPER_COMPACT_TRANSPORT_PADDING),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = contract::previous) {
                Icon(
                    Icons.Filled.SkipPrevious,
                    contentDescription = "Previous",
                    modifier = Modifier.size(TRANSPORT_ICON_SIZE),
                    tint = Color.White,
                )
            }
            Spacer(modifier = Modifier.size(PLAY_BUTTON_SIZE))
            IconButton(onClick = contract::next) {
                Icon(
                    Icons.Filled.SkipNext,
                    contentDescription = "Next",
                    modifier = Modifier.size(TRANSPORT_ICON_SIZE),
                    tint = Color.White,
                )
            }
        }

        IconButton(
            onClick = contract::togglePlay,
            modifier = Modifier.size(PLAY_BUTTON_SIZE),
        ) {
            Icon(
                imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                contentDescription = if (state.isPlaying) "Pause" else "Play",
                modifier = Modifier.size(PLAY_ICON_SIZE),
                tint = Color.White,
            )
        }
    }
}

// ── Compact Player Content (controls on the cover art) ─────────────────

/**
 * The cover art of the Compact layout together with the playback overlay that is drawn on top of
 * it, and the gestures that drive both.
 *
 * The overlay — the play/pause, previous and next controls, the seek bar and the half-black
 * translucent mask — starts hidden, so the Compact screen opens on the bare cover art. A single
 * tap anywhere on the cover toggles it and a double tap pauses or resumes playback; the two are
 * told apart inside [COMPACT_DOUBLE_TAP_WINDOW_MS], and only the single tap may toggle the
 * overlay. Tapping the mask of a visible overlay is just such a cover tap, so it hides the
 * overlay at once instead of waiting out the countdown.
 *
 * While the overlay is up it fades out on its own after [COMPACT_OVERLAY_AUTO_HIDE_MS] of
 * silence, and any interaction with it — a control press, a seek, or a cover tap that leaves it
 * visible — restarts that countdown. The countdown is keyed on [CompactOverlay.autoHideToken],
 * so a restart is a state change rather than a second timer to cancel.
 *
 * The mask is laid out but takes no pointer events of its own, which is what keeps the cover's
 * swipe gestures alive under the overlay and keeps a press on a control from also reaching the
 * cover's tap handler.
 */
@Composable
private fun CompactCoverArea(
    state: PlayerUiState,
    contract: PlayerContract,
    onSwipeLeft: () -> Unit,
    onSwipeRight: () -> Unit,
    onSwipeDown: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var overlay by remember { mutableStateOf(CompactOverlay.hidden()) }

    LaunchedEffect(overlay.visible, overlay.autoHideToken) {
        if (!overlay.visible) return@LaunchedEffect
        delay(COMPACT_OVERLAY_AUTO_HIDE_MS)
        overlay = overlay.reduce(CompactOverlayEvent.AUTO_HIDE_ELAPSED)
    }

    val coverQueue = rememberCoverQueue(state)

    Box(modifier = modifier.fillMaxWidth().aspectRatio(1f)) {
        SwipeableCoverArt(
            tracks = coverQueue.tracks,
            currentIndex = coverQueue.currentIndex,
            currentFallbackCover = state.nowPlaying?.coverUrl,
            onSwipeLeft = onSwipeLeft,
            onSwipeRight = onSwipeRight,
            onSwipeDown = onSwipeDown,
            modifier = Modifier.fillMaxSize(),
            square = false,
            onTap = { overlay = overlay.reduce(CompactOverlayEvent.COVER_TAP) },
            onDoubleTap = contract::togglePlay,
            // The overlay lives inside the cover page, so the scrim and controls travel
            // with the artwork while it is dragged instead of staying pinned in place.
            pageOverlay = {
                AnimatedVisibility(
                    visible = overlay.visible,
                    enter = fadeIn(tween(COMPACT_OVERLAY_FADE_MS)),
                    exit = fadeOut(tween(COMPACT_OVERLAY_FADE_MS)),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    CompactCoverControls(
                        state = state,
                        contract = contract,
                        onControlInteraction = {
                            overlay = overlay.reduce(CompactOverlayEvent.CONTROL_INTERACTION)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            },
        )
    }
}

/**
 * Playback controls drawn on top of the cover art: play/pause exactly centered,
 * previous and next tucked close to it, and the seek bar hugging the bottom edge
 * of the cover. A theme-derived [MaterialTheme.colorScheme.scrim] at
 * [COMPACT_SCRIM_ALPHA] is laid over the cover bounds only, to keep the overlaid
 * controls legible. Sizes scale with the cover so the controls stay centered and
 * tappable in both orientations. The scrim does not consume pointer events, so
 * swipe gestures on the cover art underneath still work, while the buttons and
 * the seek bar consume their own touches.
 *
 * @param onControlInteraction called on every press of the controls and of the seek bar, so
 * the owner can count the press as activity and restart the overlay's auto-hide countdown.
 */
@Composable
private fun CompactCoverControls(
    state: PlayerUiState,
    contract: PlayerContract,
    onControlInteraction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val coverExtent = minOf(maxWidth, maxHeight)
        val playButtonSize = (coverExtent * COMPACT_PLAY_BUTTON_COVER_RATIO)
            .coerceIn(COMPACT_PLAY_BUTTON_MIN, COMPACT_PLAY_BUTTON_MAX)
        val playIconSize = (coverExtent * COMPACT_PLAY_ICON_COVER_RATIO)
            .coerceIn(COMPACT_TRANSPORT_ICON_MIN, playButtonSize)
        val transportIconSize = (coverExtent * COMPACT_TRANSPORT_ICON_COVER_RATIO)
            .coerceIn(COMPACT_TRANSPORT_ICON_MIN, COMPACT_TRANSPORT_ICON_MAX)
        val transportGap = (coverExtent * COMPACT_TRANSPORT_GAP_COVER_RATIO)
            .coerceIn(COMPACT_TRANSPORT_GAP_MIN, COMPACT_TRANSPORT_GAP_MAX)
        val sidePadding = (coverExtent * COMPACT_EDGE_INSET_COVER_RATIO)
            .coerceAtMost(COMPACT_SEEK_MAX_HORIZONTAL_PADDING)
        val bottomPadding = (coverExtent * COMPACT_EDGE_INSET_COVER_RATIO)
            .coerceAtMost(COMPACT_SEEK_MAX_BOTTOM_PADDING)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    MaterialTheme.colorScheme.scrim.copy(alpha = COMPACT_SCRIM_ALPHA),
                ),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(transportGap, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = {
                    onControlInteraction()
                    contract.previous()
                },
            ) {
                Icon(
                    Icons.Filled.SkipPrevious,
                    contentDescription = "Previous",
                    modifier = Modifier.size(transportIconSize),
                )
            }
            IconButton(
                onClick = {
                    onControlInteraction()
                    contract.togglePlay()
                },
                modifier = Modifier.size(playButtonSize),
            ) {
                Icon(
                    imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (state.isPlaying) "Pause" else "Play",
                    modifier = Modifier.size(playIconSize),
                )
            }
            IconButton(
                onClick = {
                    onControlInteraction()
                    contract.next()
                },
            ) {
                Icon(
                    Icons.Filled.SkipNext,
                    contentDescription = "Next",
                    modifier = Modifier.size(transportIconSize),
                )
            }
        }

        FullPlayerSeekBar(
            state = state,
            contract = contract,
            horizontalPadding = sidePadding,
            onInteraction = onControlInteraction,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(bottom = bottomPadding),
        )
    }
}

// ── Portrait Player Content (original) ────────────────────────────────

@Composable
private fun PortraitPlayerContent(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onLyricsTap: () -> Unit,
    onInfoTap: () -> Unit,
    onQueueClick: () -> Unit,
    controlsOnCover: Boolean = false,
) {
    val coverQueue = rememberCoverQueue(state)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Collapse button
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.Filled.KeyboardArrowDown,
                    contentDescription = "Collapse player",
                    modifier = Modifier.size(32.dp),
                )
            }
            SleepTimerControl(state = state, contract = contract)
            Spacer(modifier = Modifier.weight(1f))
            IconButton(onClick = onQueueClick) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.QueueMusic,
                    contentDescription = "Queue",
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
            IconButton(onClick = onInfoTap) {
                Icon(
                    imageVector = Icons.Filled.Info,
                    contentDescription = "Song info",
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
        }

        // Cover art with swipe gestures
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = HORIZONTAL_PADDING),
        ) {
            if (controlsOnCover) {
                CompactCoverArea(
                    state = state,
                    contract = contract,
                    onSwipeLeft = contract::next,
                    onSwipeRight = contract::previousTrack,
                    onSwipeDown = onBack,
                )
            } else {
                SwipeableCoverArt(
                    tracks = coverQueue.tracks,
                    currentIndex = coverQueue.currentIndex,
                    currentFallbackCover = state.nowPlaying?.coverUrl,
                    onSwipeLeft = contract::next,
                    onSwipeRight = contract::previousTrack,
                    onSwipeDown = onBack,
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        // Title
        Text(
            text = state.nowPlaying?.title.orEmpty(),
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = HORIZONTAL_PADDING),
        )

        // Artist
        Text(
            text = state.nowPlaying?.artist.orEmpty(),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = HORIZONTAL_PADDING),
        )

        // Seek bar, time labels and transport controls — omitted in compact mode,
        // where they are drawn on top of the cover art instead.
        if (!controlsOnCover) {
            // Seek bar (only seeks on release)
            FullPlayerSeekBar(state = state, contract = contract)

            // Time labels
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = HORIZONTAL_PADDING),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = DurationFormat.format(state.positionMs),
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(
                    text = DurationFormat.format(state.durationMs),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Transport controls
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset(y = -NORMAL_TRANSPORT_UP_OFFSET),
                horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = contract::previous) {
                    Icon(
                        Icons.Filled.SkipPrevious,
                        contentDescription = "Previous",
                        modifier = Modifier.size(TRANSPORT_ICON_SIZE),
                    )
                }

                IconButton(
                    onClick = contract::togglePlay,
                    modifier = Modifier.size(PLAY_BUTTON_SIZE),
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (state.isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(PLAY_ICON_SIZE),
                    )
                }

                IconButton(onClick = contract::next) {
                    Icon(
                        Icons.Filled.SkipNext,
                        contentDescription = "Next",
                        modifier = Modifier.size(TRANSPORT_ICON_SIZE),
                    )
                }
            }
        }

        if (controlsOnCover) {
            Spacer(modifier = Modifier.height(COMPACT_LYRICS_TOP_SPACING))
        }

        // Lyrics mini-view (fills remaining space)
        LyricsMiniView(
            lyrics = state.lyrics,
            positionMs = state.positionMs,
            onTap = onLyricsTap,
            onRetryLyrics = contract::retryLyrics,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = HORIZONTAL_PADDING),
        )

        if (!controlsOnCover) {
            Spacer(modifier = Modifier.height(NORMAL_LYRICS_BOTTOM_SPACING))
        }
    }
}

// ── Landscape Player Content ──────────────────────────────────────────

/**
 * One half of the landscape split. What a half draws is decided by which half it is: [CONTROLS]
 * owns the top button bar — so the bar sits on the cover-art side of the split and is drawn
 * exactly once in either controls-side variant — while [LYRICS] draws the lyrics and nothing else.
 */
internal enum class LandscapePanel(val drawsTopBar: Boolean) {
    CONTROLS(drawsTopBar = true),
    LYRICS(drawsTopBar = false),
}

/**
 * The two halves of the landscape split, in the order they are drawn: the lyrics half takes the
 * side the controls half is not on.
 *
 * @param controlsSide the stored landscape controls side, `"left"` or `"right"`.
 */
internal fun landscapePanels(controlsSide: String): List<LandscapePanel> =
    if (controlsSide == "left") {
        listOf(LandscapePanel.CONTROLS, LandscapePanel.LYRICS)
    } else {
        listOf(LandscapePanel.LYRICS, LandscapePanel.CONTROLS)
    }

@Composable
private fun LandscapePlayerContent(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onLyricsTap: () -> Unit,
    onInfoTap: () -> Unit,
    onQueueClick: () -> Unit,
    controlsSide: String = "left",
    controlsOnCover: Boolean = false,
) {
    val panels = landscapePanels(controlsSide)

    Row(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        panels.forEachIndexed { index, panel ->
            if (index > 0) {
                VerticalDivider()
            }

            when (panel) {
                LandscapePanel.CONTROLS -> ControlsPanel(
                    state = state,
                    contract = contract,
                    onBack = onBack,
                    onInfoTap = onInfoTap,
                    onQueueClick = onQueueClick,
                    showTopBar = panel.drawsTopBar,
                    controlsOnCover = controlsOnCover,
                    modifier = Modifier
                        .fillMaxHeight()
                        .widthIn(max = LANDSCAPE_LEFT_PANEL_MAX_WIDTH)
                        .weight(0.45f),
                )

                LandscapePanel.LYRICS -> LyricsPanel(
                    state = state,
                    contract = contract,
                    onLyricsTap = onLyricsTap,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

// ── Landscape Controls Panel ──────────────────────────────────────────

@Composable
private fun ControlsPanel(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onInfoTap: () -> Unit,
    onQueueClick: () -> Unit,
    modifier: Modifier = Modifier,
    showTopBar: Boolean = false,
    controlsOnCover: Boolean = false,
) {
    val coverQueue = rememberCoverQueue(state)
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (showTopBar) {
            LandscapeTopBar(
                state = state,
                contract = contract,
                onBack = onBack,
                onQueueClick = onQueueClick,
                onInfoTap = onInfoTap,
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = LANDSCAPE_ARTWORK_MAX_WIDTH)
                    .aspectRatio(1f)
                    .padding(horizontal = 8.dp),
            ) {
                if (controlsOnCover) {
                    CompactCoverArea(
                        state = state,
                        contract = contract,
                        onSwipeLeft = contract::next,
                        onSwipeRight = contract::previousTrack,
                        onSwipeDown = { },
                    )
                } else {
                    SwipeableCoverArt(
                        tracks = coverQueue.tracks,
                        currentIndex = coverQueue.currentIndex,
                        currentFallbackCover = state.nowPlaying?.coverUrl,
                        onSwipeLeft = contract::next,
                        onSwipeRight = contract::previousTrack,
                        onSwipeDown = { },
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = state.nowPlaying?.title.orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
            )

            Text(
                text = state.nowPlaying?.artist.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
            )

            // Seek bar, time labels and transport controls — omitted in compact mode,
            // where they are drawn on top of the cover art instead.
            if (!controlsOnCover) {
                Spacer(modifier = Modifier.height(4.dp))

                FullPlayerSeekBar(state = state, contract = contract)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = HORIZONTAL_PADDING),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = DurationFormat.format(state.positionMs),
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Text(
                        text = DurationFormat.format(state.durationMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = contract::previous) {
                        Icon(
                            Icons.Filled.SkipPrevious,
                            contentDescription = "Previous",
                            modifier = Modifier.size(TRANSPORT_ICON_SIZE),
                        )
                    }

                    IconButton(
                        onClick = contract::togglePlay,
                        modifier = Modifier.size(PLAY_BUTTON_SIZE),
                    ) {
                        Icon(
                            imageVector = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (state.isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(PLAY_ICON_SIZE),
                        )
                    }

                    IconButton(onClick = contract::next) {
                        Icon(
                            Icons.Filled.SkipNext,
                            contentDescription = "Next",
                            modifier = Modifier.size(TRANSPORT_ICON_SIZE),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricsPanel(
    state: PlayerUiState,
    contract: PlayerContract,
    onLyricsTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LyricsMiniView(
        lyrics = state.lyrics,
        positionMs = state.positionMs,
        onTap = onLyricsTap,
        onRetryLyrics = contract::retryLyrics,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 8.dp),
    )
}

// ── Landscape Top Bar ─────────────────────────────────────────────────

@Composable
private fun LandscapeTopBar(
    state: PlayerUiState,
    contract: PlayerContract,
    onBack: () -> Unit,
    onQueueClick: () -> Unit,
    onInfoTap: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                imageVector = Icons.Filled.KeyboardArrowDown,
                contentDescription = "Collapse player",
                modifier = Modifier.size(28.dp),
            )
        }
        SleepTimerControl(state = state, contract = contract)
        Spacer(modifier = Modifier.weight(1f))
        landscapeTopBarActions().forEach { action ->
            LandscapeTopBarActionButton(
                action = action,
                onClick = when (action) {
                    FullPlayerTopBarAction.QUEUE -> onQueueClick
                    FullPlayerTopBarAction.INFO -> onInfoTap
                },
            )
        }
    }
}

// ── Landscape Top Bar Actions ─────────────────────────────────────────

/**
 * The trailing icon buttons of the landscape full-player top bar, in the order they are drawn.
 *
 * [description] is the button's accessible name, so it names the action the button performs
 * rather than the icon that stands for it — the queue button is announced as "Queue", exactly
 * like the one in the super-compact bar.
 */
internal enum class FullPlayerTopBarAction(
    val description: String,
    val icon: ImageVector,
) {
    QUEUE("Queue", Icons.AutoMirrored.Filled.QueueMusic),
    INFO("Song info", Icons.Filled.Info),
}

/**
 * The buttons the landscape top bar draws at its trailing edge, queue before song info.
 *
 * The queue button is present in every landscape layout — normal and compact alike — so the
 * queue sheet is reachable in either orientation, and it sits ahead of the info button, where
 * the super-compact bar puts it, without touching the collapse and sleep-timer controls at the
 * leading edge.
 */
internal fun landscapeTopBarActions(): List<FullPlayerTopBarAction> =
    listOf(FullPlayerTopBarAction.QUEUE, FullPlayerTopBarAction.INFO)

@Composable
private fun LandscapeTopBarActionButton(
    action: FullPlayerTopBarAction,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick) {
        Icon(
            imageVector = action.icon,
            contentDescription = action.description,
            modifier = Modifier.size(LANDSCAPE_TOP_BAR_ICON_SIZE),
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
        )
    }
}

@Composable
private fun VerticalDivider() {
    Spacer(
        modifier = Modifier
            .width(1.dp)
            .fillMaxHeight()
            .padding(vertical = 16.dp)
            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)),
    )
}

// ── Swipeable Cover Art ───────────────────────────────────────────────

/**
 * Waits for the current press to finish and reports whether it ended as a plain tap.
 *
 * A press that was taken over on the way — dragged past the touch slop, or consumed by a
 * control drawn on top of the cover — is not a tap, so the cover leaves it alone. The
 * consumption is read on the [PointerEventPass.Final] pass, after every other handler has had
 * its say, which is why a swipe and a button press can both be told apart from a tap here.
 */
private suspend fun AwaitPointerEventScope.awaitUnconsumedTap(): Boolean {
    awaitFirstDown(requireUnconsumed = false)
    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.all { it.changedToUp() }) return true
        if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) return false
    }
}

/**
 * Tells a single cover tap apart from a double one.
 *
 * The first tap of a possible pair does nothing yet: it arms a countdown of
 * [COMPACT_DOUBLE_TAP_WINDOW_MS] and waits. A second tap landing inside that window cancels
 * the countdown and reports a double tap, so the first tap never fires and the overlay is not
 * toggled on the way. A tap with no partner lets the countdown run out and reports a single
 * tap. Dragged or already-consumed presses are ignored entirely, so they neither arm nor fire
 * anything and the cover's swipe gestures keep working untouched.
 */
private suspend fun PointerInputScope.detectCoverTaps(
    onSingleTap: () -> Unit,
    onDoubleTap: () -> Unit,
) {
    coroutineScope {
        val scope = this
        var singleTapPending = false
        var singleTapCountdown: Job? = null

        awaitEachGesture {
            if (!awaitUnconsumedTap()) return@awaitEachGesture

            when (coverTapAction(isDoubleTap = singleTapPending)) {
                CoverTapAction.TOGGLE_PLAYBACK -> {
                    singleTapPending = false
                    singleTapCountdown?.cancel()
                    onDoubleTap()
                }

                CoverTapAction.TOGGLE_OVERLAY -> {
                    singleTapPending = true
                    singleTapCountdown = scope.launch {
                        delay(COMPACT_DOUBLE_TAP_WINDOW_MS)
                        singleTapPending = false
                        onSingleTap()
                    }
                }
            }
        }
    }
}

/**
 * Rendering-time grayscale filter for the empty-track SVG cover only.
 *
 * Applied via Compose [ColorFilter] on the SVG [AsyncImage], so the `no_song_cover.svg`
 * bytes stay untouched and the real cover art (a separate layer that never gets this
 * filter) keeps its full colour. Works with Coil's SvgDecoder output because
 * [AsyncImage]'s `colorFilter` is applied at Compose draw time to whatever the painter
 * holds (SvgDecoder renders to a bitmap drawable), not at decode time.
 */
private val EmptyCoverGrayscaleFilter =
    ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) })

/** Milliseconds the cover slide takes to commit or snap back after release. */
private const val COVER_SWIPE_ANIMATION_MS = 220

/** Gap between adjacent cover pages in the rolling window. */
private val COVER_PAGE_SPACING = 24.dp

/** Safety net that releases a committed swipe if the player never reports the track change. */
private const val COVER_PENDING_TIMEOUT_MS = 1_000L

private enum class CoverDragAxis { NONE, HORIZONTAL, VERTICAL }

/** Where a cover page sits in the rolling window. */
private enum class CoverPageRole { PREVIOUS, CURRENT, NEXT }

/**
 * A track the cover carousel can render, described by where its artwork comes from rather
 * than by a decoded image: the filesystem existence check happens lazily only for the few
 * pages currently on screen, never for the whole queue on every track change.
 */
internal data class CoverTrack(
    val key: String,
    val localPath: String?,
    val remoteUrl: String?,
)

/** The ordered queue of cover pages and the player's current index in it. */
internal data class CoverQueue(
    val tracks: List<CoverTrack>,
    val currentIndex: Int,
)

/** One keyed page of the rolling cover window. */
private data class CoverPageSpec(
    val track: CoverTrack,
    val role: CoverPageRole,
)

@Composable
private fun rememberCoverQueue(state: PlayerUiState): CoverQueue {
    val queue = state.queue
    val nowPlaying = state.nowPlaying
    val tracks = if (queue.isNotEmpty()) {
        remember(queue) {
            queue.mapIndexed { index, item ->
                CoverTrack(
                    key = item.songId.ifEmpty { "queue-$index" },
                    localPath = item.coverArtLocalPath,
                    remoteUrl = item.coverUrl,
                )
            }
        }
    } else {
        listOfNotNull(
            nowPlaying?.let { track ->
                CoverTrack(
                    key = track.id.ifEmpty { "now-playing" },
                    localPath = null,
                    remoteUrl = track.coverUrl as? String,
                )
            },
        )
    }
    val currentIndex = if (queue.isNotEmpty()) {
        remember(queue) { queue.indexOfFirst { it.isCurrent }.coerceAtLeast(0) }
    } else {
        0
    }
    return CoverQueue(tracks = tracks, currentIndex = currentIndex)
}

/** One page of the cover carousel: the artwork (or empty-track SVG) plus the optional overlay. */
@Composable
private fun CoverArtPage(
    track: CoverTrack,
    fallbackCover: Any?,
    artSizePx: Int,
    shape: Shape,
    modifier: Modifier = Modifier,
    overlay: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val coverUrl = remember(track.localPath, track.remoteUrl, fallbackCover) {
        coverImageModel(track.localPath, track.remoteUrl) ?: fallbackCover
    }
    val emptyCoverRequest =
        remember(context, artSizePx) {
            ImageRequest.Builder(context).data(EMPTY_COVER_ASSET_URI).size(artSizePx).build()
        }
    val coverRequest =
        remember(context, coverUrl, artSizePx) {
            ImageRequest.Builder(context).data(coverUrl).size(artSizePx).build()
        }
    Box(modifier = modifier.clip(shape)) {
        if (hasCoverArt(coverUrl)) {
            AsyncImage(
                model = coverRequest,
                contentDescription = "Album art",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            AsyncImage(
                model = emptyCoverRequest,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                colorFilter = EmptyCoverGrayscaleFilter,
            )
        }
        if (overlay != null) {
            overlay()
        }
    }
}

@Composable
private fun SwipeableCoverArt(
    tracks: List<CoverTrack>,
    currentIndex: Int,
    currentFallbackCover: Any?,
    onSwipeLeft: () -> Unit,
    onSwipeRight: () -> Unit,
    onSwipeDown: () -> Unit,
    modifier: Modifier = Modifier,
    gesturesEnabled: Boolean = true,
    square: Boolean = true,
    shape: Shape = RoundedCornerShape(20.dp),
    onTap: (() -> Unit)? = null,
    onDoubleTap: (() -> Unit)? = null,
    pageOverlay: (@Composable () -> Unit)? = null,
) {
    var offsetX by remember { mutableFloatStateOf(0f) }
    var containerWidthPx by remember { mutableIntStateOf(0) }
    val pageSpacingPx = with(LocalDensity.current) { COVER_PAGE_SPACING.roundToPx() }
    val pageStridePx = containerWidthPx + pageSpacingPx

    // Rapid swipes move the carousel optimistically before the player state catches up:
    // optimisticKey is the track the user has already swiped to, and the visible index is
    // looked up by that key in the full queue. Several swipes can therefore chain ahead of
    // playback without waiting for an intermediate state emission.
    val safeStateIndex = if (tracks.isEmpty()) 0 else currentIndex.coerceIn(0, tracks.lastIndex)
    val stateKey = tracks.getOrNull(safeStateIndex)?.key
    var optimisticKey by remember { mutableStateOf<String?>(null) }
    val visualIndex = remember(tracks, safeStateIndex, optimisticKey) {
        val optimisticIndex = optimisticKey
            ?.let { key -> tracks.indexOfFirst { it.key == key } }
            ?: -1
        if (optimisticIndex >= 0) optimisticIndex else safeStateIndex
    }

    // Drop the optimistic position as soon as the player reports that track (or the queue
    // no longer contains it); the safety timeout covers a transition that never arrives.
    LaunchedEffect(stateKey, optimisticKey) {
        if (optimisticKey != null && optimisticKey == stateKey) {
            optimisticKey = null
        }
    }
    LaunchedEffect(tracks, optimisticKey) {
        if (optimisticKey != null && tracks.none { it.key == optimisticKey }) {
            optimisticKey = null
        }
    }
    LaunchedEffect(optimisticKey) {
        if (optimisticKey != null) {
            delay(COVER_PENDING_TIMEOUT_MS)
            optimisticKey = null
        }
    }

    // Read through the current value rather than keying the pointer input on the callbacks, so
    // a position tick that hands us fresh lambdas cannot restart the gesture coroutine mid-tap.
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)
    val currentOnSwipeLeft by rememberUpdatedState(onSwipeLeft)
    val currentOnSwipeRight by rememberUpdatedState(onSwipeRight)
    val currentOnSwipeDown by rememberUpdatedState(onSwipeDown)
    val currentTracks by rememberUpdatedState(tracks)
    val currentVisualIndex by rememberUpdatedState(visualIndex)
    val currentPageSpacing by rememberUpdatedState(pageSpacingPx)

    val gestureModifier = if (gesturesEnabled) {
        // The drag handler comes first so it consumes a swipe before the tap handler ever
        // looks at the same press, which is what keeps a swipe from reading as a tap.
        Modifier
            .pointerInput(Unit) {
                coroutineScope {
                    var animationJob: Job? = null

                    fun settleTo(target: Float) {
                        animationJob?.cancel()
                        animationJob = launch {
                            animate(
                                initialValue = offsetX,
                                targetValue = target,
                                animationSpec = tween(
                                    durationMillis = COVER_SWIPE_ANIMATION_MS,
                                    easing = FastOutSlowInEasing,
                                ),
                            ) { value, _ ->
                                offsetX = value
                            }
                        }
                    }

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val velocityTracker = VelocityTracker()
                        velocityTracker.addPosition(down.uptimeMillis, down.position)
                        var axis = CoverDragAxis.NONE
                        var dragStartOffset = 0f
                        var dragDeltaX = 0f
                        var lastY = down.position.y

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            // A control drawn on the cover (seek bar, button) consumes its own
                            // gesture first; leave that drag alone instead of swiping the page.
                            if (change.isConsumed) break
                            velocityTracker.addPosition(change.uptimeMillis, change.position)
                            val pressed = change.pressed

                            if (axis == CoverDragAxis.NONE && pressed) {
                                val totalX = change.position.x - down.position.x
                                val totalY = change.position.y - down.position.y
                                val slop = viewConfiguration.touchSlop
                                if (abs(totalX) > slop || abs(totalY) > slop) {
                                    axis = if (abs(totalX) >= abs(totalY)) {
                                        CoverDragAxis.HORIZONTAL
                                    } else {
                                        CoverDragAxis.VERTICAL
                                    }
                                    if (axis == CoverDragAxis.HORIZONTAL) {
                                        animationJob?.cancel()
                                        dragStartOffset = offsetX
                                    }
                                }
                            }

                            if (axis == CoverDragAxis.HORIZONTAL) {
                                change.consume()
                                dragDeltaX = change.position.x - down.position.x
                                val desired = dragStartOffset + dragDeltaX
                                val spacing = currentPageSpacing
                                val tracksNow = currentTracks
                                val indexNow = currentVisualIndex
                                offsetX = clampCoverDragOffset(
                                    offsetX = desired,
                                    viewportWidthPx = containerWidthPx,
                                    hasPrevious = indexNow > 0,
                                    hasNext = indexNow < tracksNow.lastIndex,
                                    pageSpacingPx = spacing,
                                )
                            } else if (axis == CoverDragAxis.VERTICAL) {
                                change.consume()
                                lastY = change.position.y
                            }

                            if (!pressed) break
                        }

                        when (axis) {
                            CoverDragAxis.HORIZONTAL -> {
                                val velocity = velocityTracker.calculateVelocity().x
                                // Judge the gesture by how far the finger travelled, not by
                                // the absolute page offset: during a fast follow-up swipe the
                                // page can still be carrying the previous settle animation's
                                // residual offset.
                                val direction = coverSwipeTarget(
                                    offsetX = dragDeltaX,
                                    velocityX = velocity,
                                    viewportWidthPx = containerWidthPx,
                                )
                                val tracksNow = currentTracks
                                val indexNow = currentVisualIndex
                                val targetTrack = when (direction) {
                                    CoverSwipeDirection.NEXT -> tracksNow.getOrNull(indexNow + 1)
                                    CoverSwipeDirection.PREVIOUS -> tracksNow.getOrNull(indexNow - 1)
                                    null -> null
                                }
                                if (direction != null && targetTrack != null) {
                                    val stride = containerWidthPx + currentPageSpacing
                                    // Commit the move right away so rapid swipes keep chaining
                                    // even while the previous page is still settling. Shifting
                                    // the visual index and the offset together keeps every
                                    // page at the same screen position; the offset then
                                    // animates from the shifted value to zero so the new
                                    // current cover glides into the centre.
                                    val shiftedOffset =
                                        if (direction == CoverSwipeDirection.NEXT) {
                                            offsetX + stride
                                        } else {
                                            offsetX - stride
                                        }
                                    optimisticKey = targetTrack.key
                                    offsetX = shiftedOffset
                                    if (direction == CoverSwipeDirection.NEXT) {
                                        currentOnSwipeLeft()
                                    } else {
                                        currentOnSwipeRight()
                                    }
                                    settleTo(0f)
                                } else {
                                    settleTo(0f)
                                }
                            }

                            CoverDragAxis.VERTICAL -> {
                                val velocityY = velocityTracker.calculateVelocity().y
                                val verticalDistance = lastY - down.position.y
                                if (abs(verticalDistance) > SWIPE_THRESHOLD ||
                                    abs(velocityY) >= COVER_SWIPE_VELOCITY_THRESHOLD_PX_PER_SEC
                                ) {
                                    currentOnSwipeDown()
                                }
                            }

                            CoverDragAxis.NONE -> Unit
                        }
                    }
                }
            }
            .then(
                if (onTap == null && onDoubleTap == null) {
                    Modifier
                } else {
                    Modifier.pointerInput(Unit) {
                        detectCoverTaps(
                            onSingleTap = { currentOnTap?.invoke() },
                            onDoubleTap = { currentOnDoubleTap?.invoke() },
                        )
                    }
                },
            )
    } else {
        Modifier
    }

    val sizeModifier = if (square) {
        modifier.fillMaxWidth().aspectRatio(1f)
    } else {
        modifier
    }

    // Decode bound for the cover: the drawn edge length in pixels, so neither layer is
    // decoded at the source resolution (embedded art can be up to 1280 px). A square cover
    // is width-bounded, while the super-compact full-bleed cover may be height-bounded.
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val artSizePx = with(density) {
        val widthPx = configuration.screenWidthDp.dp.roundToPx()
        val heightPx = configuration.screenHeightDp.dp.roundToPx()
        (if (square) widthPx else maxOf(widthPx, heightPx)).coerceAtLeast(1)
    }
    val stridePxFloat = pageStridePx.toFloat()
    val previousTrack = tracks.getOrNull(visualIndex - 1)
    val nextTrack = tracks.getOrNull(visualIndex + 1)
    val currentTrack = tracks.getOrNull(visualIndex)
    // A flat, keyed page list keeps every track page alive across a commit and across the
    // player state catching up: Compose moves the existing page (and its already-loaded
    // Coil image) between roles instead of disposing it and decoding the artwork again.
    val pages = buildList {
        if (containerWidthPx > 0 && previousTrack != null) {
            add(CoverPageSpec(track = previousTrack, role = CoverPageRole.PREVIOUS))
        }
        if (containerWidthPx > 0 && nextTrack != null) {
            add(CoverPageSpec(track = nextTrack, role = CoverPageRole.NEXT))
        }
        if (currentTrack != null) {
            add(CoverPageSpec(track = currentTrack, role = CoverPageRole.CURRENT))
        }
    }

    Box(
        modifier = sizeModifier
            .clip(shape)
            .onSizeChanged { containerWidthPx = it.width }
            .then(gestureModifier),
    ) {
        pages.forEach { page ->
            key(page.track.key) {
                CoverArtPage(
                    track = page.track,
                    fallbackCover =
                        if (page.track.key == stateKey) currentFallbackCover else null,
                    artSizePx = artSizePx,
                    shape = shape,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            translationX = when (page.role) {
                                CoverPageRole.PREVIOUS -> offsetX - stridePxFloat
                                CoverPageRole.NEXT -> offsetX + stridePxFloat
                                CoverPageRole.CURRENT -> offsetX
                            }
                        },
                    overlay = pageOverlay,
                )
            }
        }
    }
}

/**
 * Whether [coverUrl] carries real artwork worth rendering: non-null, non-blank strings and
 * non-empty byte arrays. Anything else makes [SwipeableCoverArt] fall back to the grayscale
 * empty-track SVG.
 */
internal fun hasCoverArt(coverUrl: Any?): Boolean = when (coverUrl) {
    null -> false
    is String -> coverUrl.isNotBlank()
    is ByteArray -> coverUrl.isNotEmpty()
    else -> true
}

// ── Seek Bar (seeks on release only) ──────────────────────────────────

@Composable
private fun FullPlayerSeekBar(
    state: PlayerUiState,
    contract: PlayerContract,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = HORIZONTAL_PADDING,
    trackHeight: Dp = 4.dp,
    thumbSize: Dp = 12.dp,
    activeTrackColor: Color = MaterialTheme.colorScheme.primary,
    inactiveTrackColor: Color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f),
    onInteraction: () -> Unit = {},
) {
    val maxMs = if (state.durationMs > 0) state.durationMs else 1L
    val interactionSource = remember { MutableInteractionSource() }

    // Track whether the user is dragging.
    var isDragging by remember { mutableStateOf(false) }
    // The position to display while dragging (overrides state.positionMs).
    var dragPosition by remember { mutableFloatStateOf(0f) }

    // Observe interaction source to detect drag start/end.
    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is PressInteraction.Press -> {
                    onInteraction()
                    isDragging = true
                    dragPosition = state.positionMs.coerceIn(0L, maxMs).toFloat()
                }
                is PressInteraction.Release, is PressInteraction.Cancel -> {
                    isDragging = false
                }
            }
        }
    }

    val displayPosition = if (isDragging) {
        dragPosition
    } else {
        state.positionMs.coerceIn(0L, maxMs).toFloat()
    }

    Slider(
        value = displayPosition,
        onValueChange = { value ->
            onInteraction()
            isDragging = true
            dragPosition = value
        },
        onValueChangeFinished = {
            onInteraction()
            contract.seekTo(dragPosition.toLong())
            isDragging = false
        },
        valueRange = 0f..maxMs.toFloat(),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding),
        interactionSource = interactionSource,
        track = { sliderState ->
            SliderDefaults.Track(
                sliderState = sliderState,
                modifier = Modifier.height(trackHeight),
                thumbTrackGapSize = 0.dp,
                colors = SliderDefaults.colors(
                    activeTrackColor = activeTrackColor,
                    inactiveTrackColor = inactiveTrackColor,
                ),
            )
        },
        thumb = {
            SliderDefaults.Thumb(
                interactionSource = interactionSource,
                modifier = Modifier.offset(y = (SLIDER_MIN_TRACK_HEIGHT - thumbSize) / 2),
                thumbSize = DpSize(thumbSize, thumbSize),
            )
        },
    )
}

// ── Lyrics Mini View ──────────────────────────────────────────────────

@Composable
private fun LyricsMiniView(
    lyrics: String?,
    positionMs: Long,
    onTap: () -> Unit,
    onRetryLyrics: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(lyrics) { lyrics?.let { parseLrc(it) } ?: emptyList() }
    val currentIndex = remember(parsed, positionMs) { currentLineIndex(parsed, positionMs) }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            .clickable {
                if (lyrics != null && parsed.isNotEmpty()) onTap() else onRetryLyrics()
            }
            // No navigationBarsPadding here: the outer PortraitPlayerContent
            // already applies statusBarsPadding()+navigationBarsPadding().
            // An inner inset would double-pad when visible.
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (lyrics == null || parsed.isEmpty()) {
            Text(
                text = if (lyrics == null) "No lyrics available" else "No lyrics",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Tap to retry",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center,
            )
        } else {
            val listState = rememberLazyListState()
            var viewportSize by remember { mutableStateOf(IntSize.Zero) }

            // Keyed on the parsed lyrics, the active line and the viewport, so the scroll is
            // issued once per track or line change instead of on every position update, and is
            // re-aimed when the box has been measured again after a resize. Playback before the
            // first timestamp asks for the same top every time, so it settles there once instead of
            // resetting the box on every position update.
            LaunchedEffect(parsed, currentIndex, viewportSize) {
                val target = miniLyricsAutoScrollTarget(
                    currentIndex = currentIndex,
                    lineCount = parsed.size,
                    viewportMeasured = viewportSize.width > 0 && viewportSize.height > 0,
                ) ?: return@LaunchedEffect
                listState.animateToLyricsTarget(target)
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { viewportSize = it },
                horizontalAlignment = Alignment.CenterHorizontally,
                userScrollEnabled = false,
            ) {
                itemsIndexed(
                    items = parsed,
                    key = { index, line -> "${line.timeMs}_$index" },
                    contentType = { _, _ -> "mini_lyrics_line" },
                ) { index, line ->
                    val isCurrent = index == currentIndex
                    Text(
                        text = line.text,
                        style = MaterialTheme.typography.bodyLarge.copy(
                            fontSize = if (isCurrent) 20.sp else 15.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                        ),
                        color = if (isCurrent) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                        },
                        textAlign = TextAlign.Center,
                        maxLines = if (isCurrent) Int.MAX_VALUE else 1,
                        overflow = if (isCurrent) TextOverflow.Clip else TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 10.dp),
                    )
                }
            }
        }
    }
}

// ── Lyrics Full Screen ────────────────────────────────────────────────

@Composable
private fun LyricsFullScreen(
    lyrics: String?,
    positionMs: Long,
    onBack: () -> Unit,
    onRetryLyrics: () -> Unit,
    onEdit: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onAlignLyrics: (onResult: (Boolean) -> Unit) -> Unit,
) {
    val parsed = remember(lyrics) { lyrics?.let { parseLrc(it) } ?: emptyList() }
    val currentIndex = remember(parsed, positionMs) { currentLineIndex(parsed, positionMs) }
    val context = LocalContext.current
    var aligning by remember { mutableStateOf(false) }

    // Scoping on the parsed lyrics gives every track its own list, scroll position and
    // autoscroll, so a new song starts at its own top instead of inheriting the old one.
    key(parsed) {
        val listState = rememberLazyListState()
        var viewportSize by remember { mutableStateOf(IntSize.Zero) }

        // Keyed on the active line and on the viewport, so the scroll is issued once per
        // line change instead of on every position update, and is re-aimed when the list is
        // measured again after a resize. Nothing is scrolled before the list has been measured,
        // because the item offsets that the autoscroll aims at are not known until then. Playback
        // before the first timestamp rests at the top, later lines keep the active line near the
        // top edge.
        LaunchedEffect(currentIndex, viewportSize) {
            val target = lyricsAutoScrollTarget(
                currentIndex = currentIndex,
                lineCount = parsed.size,
                viewportMeasured = viewportSize.width > 0 && viewportSize.height > 0,
            ) ?: return@LaunchedEffect
            listState.animateToLyricsTarget(target)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Header with back button
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        imageVector = Icons.Filled.KeyboardArrowDown,
                        contentDescription = "Close lyrics",
                        modifier = Modifier.size(28.dp),
                    )
                }
                Text(
                    text = "Lyrics",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(start = 4.dp),
                )
                Spacer(modifier = Modifier.weight(1f))
                IconButton(
                    onClick = {
                        if (aligning) return@IconButton
                        aligning = true
                        onAlignLyrics { success ->
                            aligning = false
                            val message = if (success) {
                                "Lyrics aligned"
                            } else {
                                "Couldn't align lyrics"
                            }
                            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        }
                    },
                    enabled = !aligning && parsed.isNotEmpty(),
                ) {
                    if (aligning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Filled.FlashOn,
                            contentDescription = "Auto-align lyrics with AI",
                        )
                    }
                }
                IconButton(onClick = onEdit, modifier = Modifier.padding(end = 8.dp)) {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Edit lyrics",
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                }
            }

            if (lyrics == null || parsed.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable { onRetryLyrics() },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No lyrics available",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "Tap to retry",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 24.dp)
                        .onSizeChanged { viewportSize = it },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    itemsIndexed(
                        items = parsed,
                        key = { index, line -> "${line.timeMs}_$index" },
                        contentType = { _, _ -> "lyrics_line" },
                    ) { index, line ->
                        LyricsFullLine(
                            line = line,
                            isCurrent = index == currentIndex,
                            onSeek = { onSeekTo(line.timeMs.coerceAtLeast(0L)) },
                        )
                    }
                }
            }
        }
    }
}

/**
 * A single line of the full lyrics list.
 *
 * The emphasis of the active line is animated instead of snapped, driven by one value that only
 * changes when this very line gains or loses focus, so an idle line never animates. Every line is
 * measured and laid out once, in the largest typography the list ever uses, and keeps that box for
 * good: the wrapping, the line height, the tap target and the space the line takes in the list all
 * come from that one measurement, so emphasising a line can never add or drop a line of text or
 * resize the item, and nothing below it moves.
 *
 * The emphasis is therefore paint only. The text is scaled inside its fixed box between the idle
 * and the active size, a second copy of the same text is smeared sideways by a fraction of the
 * font size to read as bold, and both are tinted from the idle to the active colour. The smear
 * shares the text's style, width and wrap points exactly — it is the same layout painted twice —
 * and it is drawn without semantics so the line is still announced once.
 */
@Composable
private fun LyricsFullLine(
    line: LrcLine,
    isCurrent: Boolean,
    onSeek: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val idleColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
    val activeColor = MaterialTheme.colorScheme.onSurface
    val emphasis by animateFloatAsState(
        targetValue = lyricsEmphasisTarget(isCurrent),
        animationSpec = tween(
            durationMillis = LYRICS_EMPHASIS_ANIMATION_MS,
            easing = FastOutSlowInEasing,
        ),
        label = "lyricsLineEmphasis",
    )
    val color = lyricsLineColor(idle = idleColor, active = activeColor, emphasis = emphasis)
    val visualScale = lyricsLineVisualScale(emphasis)
    val boldSpreadPx = with(LocalDensity.current) {
        (lyricsLineFontSizeSp(1f).toDp() * LYRICS_BOLD_SPREAD_FACTOR).toPx()
    } * emphasis
    val measuredStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = lyricsLineFontSizeSp(1f),
        lineHeight = (LYRICS_ACTIVE_FONT_SIZE_SP * LYRICS_LINE_HEIGHT_FACTOR).sp,
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onSeek() }
            .padding(vertical = 6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = visualScale
                    scaleY = visualScale
                },
        ) {
            Text(
                text = line.text,
                style = measuredStyle,
                color = color,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                text = line.text,
                style = measuredStyle,
                color = color,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        alpha = emphasis
                        translationX = boldSpreadPx
                    }
                    .clearAndSetSemantics { },
            )
        }
    }
}

// ── Song Info Formatting Helpers ─────────────────────────────────────

private fun formatFileSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.1f GB".format(gb)
}

private fun formatTimestamp2(epochMs: Long): String {
    val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
    return sdf.format(java.util.Date(epochMs))
}

// ── Song Info Dialog ────────────────────────────────────────────────

// The body is a fixed, half-screen-ish box: it does not grow with the number of detail
// rows, so moving from a sparse song to a fully downloaded one — or simply from one
// track to the next — never resizes the dialog under the user's fingers. Content that
// does not fit scrolls instead.
internal const val SONG_INFO_BODY_HEIGHT_FRACTION = 0.5f
private val SONG_INFO_MIN_BODY_HEIGHT = 200.dp
private val SONG_INFO_MAX_BODY_HEIGHT = 420.dp

/**
 * Height of the song-info dialog body for a [screenHeightDp]-tall window: half the
 * screen, clamped so the three editable fields plus the actions always fit on a small
 * phone and the dialog never grows into a full sheet on a tablet. Depends on the window
 * alone, never on the song, so the box is identical from one track to the next.
 *
 * @param screenHeightDp the window height in dp, as reported by the configuration.
 */
internal fun songInfoDialogBodyHeight(screenHeightDp: Float): Dp {
    if (!screenHeightDp.isFinite() || screenHeightDp <= 0f) return SONG_INFO_MAX_BODY_HEIGHT
    return (screenHeightDp * SONG_INFO_BODY_HEIGHT_FRACTION).dp
        .coerceIn(SONG_INFO_MIN_BODY_HEIGHT, SONG_INFO_MAX_BODY_HEIGHT)
}

/** The metadata the dialog is willing to persist: trimmed, with a blank album as "none". */
internal data class SongMetadataEdit(
    val title: String,
    val artists: String,
    val album: String,
) {
    /** The album as the database stores it — a track with no album stores `null`. */
    val albumOrNull: String? get() = album.ifEmpty { null }

    /** A title is the one field a song cannot do without, so a blank one blocks Save. */
    val isSavable: Boolean get() = title.isNotEmpty()
}

/**
 * Normalises the raw text-field contents into a [SongMetadataEdit] before they are
 * written, so a stray leading space in a title can never reach the database.
 */
internal fun songMetadataEdit(title: String, artists: String, album: String): SongMetadataEdit =
    SongMetadataEdit(
        title = title.trim(),
        artists = artists.trim(),
        album = album.trim(),
    )

/**
 * The message the dialog shows when it stays open, or `null` when the save succeeded.
 *
 * Success closes the dialog (the values are already in the database and on screen); any
 * failure keeps the dialog — and the edit — on screen with a readable reason, so the user
 * can fix the field or try again without retyping everything. The reason is always a
 * message chosen at the boundary, never the text of the exception that caused it.
 */
internal fun songInfoSaveError(result: SongMetadataUpdateResult): String? =
    if (result is SongMetadataUpdateResult.Failed) result.reason else null

/**
 * Editable song info: title, artists and album can be corrected and saved to the
 * database, with the remaining track details shown read-only underneath them.
 *
 * Scoped to the song the dialog was opened for, so a track change underneath (playback
 * keeps running) can never re-seed the fields — or redirect Save — onto another song.
 *
 * @param nowPlaying the track the dialog was opened for.
 * @param onDismiss invoked by Discard, by a tap outside and by system back; never writes.
 * @param onSaveMetadata persists the edit and reports the outcome back to the dialog.
 */
@Composable
private fun SongInfoDialog(
    nowPlaying: NowPlaying?,
    onDismiss: () -> Unit,
    onSaveMetadata: (
        songId: String,
        title: String,
        artists: String,
        album: String,
        onResult: (SongMetadataUpdateResult) -> Unit,
    ) -> Unit,
) {
    if (nowPlaying == null) return

    val song = remember { nowPlaying }
    var title by remember(song.id) { mutableStateOf(song.title) }
    var artists by remember(song.id) { mutableStateOf(song.artist) }
    var album by remember(song.id) { mutableStateOf(song.album) }
    var saving by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val bodyHeight = songInfoDialogBodyHeight(LocalConfiguration.current.screenHeightDp.toFloat())
    val details = remember(song) { songInfoDetails(song) }
    val edit = songMetadataEdit(title, artists, album)

    fun save() {
        if (saving) return
        saving = true
        errorMessage = null
        onSaveMetadata(song.id, edit.title, edit.artists, edit.album) { result ->
            val failure = songInfoSaveError(result)
            if (failure == null) {
                onDismiss()
            } else {
                saving = false
                errorMessage = failure
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Song Info",
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(bodyHeight),
            ) {
                errorMessage?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(bottom = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SongInfoField(
                        label = "Title",
                        value = title,
                        onValueChange = { title = it; errorMessage = null },
                    )
                    SongInfoField(
                        label = "Artists",
                        value = artists,
                        onValueChange = { artists = it; errorMessage = null },
                    )
                    SongInfoField(
                        label = "Album",
                        value = album,
                        onValueChange = { album = it; errorMessage = null },
                    )
                    Text(
                        text = "Track details",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 12.dp, bottom = 2.dp),
                    )
                    details.forEach { (label, value) ->
                        SongInfoDetail(label = label, value = value)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::save, enabled = edit.isSavable && !saving) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Discard")
            }
        },
    )
}

/**
 * A single editable metadata field. The label doubles as the field's accessible name,
 * so screen readers announce "Title, edit box" without any extra semantics.
 */
@Composable
private fun SongInfoField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** One read-only `label: value` pair from the detail list. */
@Composable
private fun SongInfoDetail(label: String, value: String) {
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * The read-only half of the dialog: everything about the track that is *not* editable
 * here. The three editable fields are deliberately absent — they are on screen as text
 * fields above, and repeating them as static text would only drift from the edit.
 */
private fun songInfoDetails(nowPlaying: NowPlaying): List<Pair<String, String>> = listOf(
    "Spotify ID" to nowPlaying.spotifyId.ifEmpty { "N/A" },
    "YouTube ID" to (nowPlaying.ytId ?: "N/A"),
    "YouTube URL" to (nowPlaying.ytUrl ?: "N/A"),
    "YouTube Name" to (nowPlaying.ytName ?: "N/A"),
    "YouTube Channel" to (nowPlaying.ytChannel ?: "N/A"),
    "File Path" to (nowPlaying.filePath ?: "N/A"),
    "Status" to nowPlaying.status.ifEmpty { "N/A" },
    "Error" to (nowPlaying.error ?: "N/A"),
    "Duration (ms)" to nowPlaying.durationMs.toString(),
    "Position" to nowPlaying.position.toString(),
    "Bitrate" to (nowPlaying.bitrate?.let { "${it} kbps" } ?: "N/A"),
    "File Size" to (nowPlaying.fileSize?.let { formatFileSize(it) } ?: "N/A"),
    "Downloaded At" to (nowPlaying.downloadedAt?.let { formatTimestamp2(it) } ?: "N/A"),
    "Lyrics Source" to (nowPlaying.lyricsSource ?: "N/A"),
    "Lyrics Edited" to if (nowPlaying.lyricsEdited) "Yes" else "No",
    "Lyrics" to (nowPlaying.lyrics?.let {
        if (it.length > 200) it.take(200) + "..." else it
    } ?: "N/A"),
)
