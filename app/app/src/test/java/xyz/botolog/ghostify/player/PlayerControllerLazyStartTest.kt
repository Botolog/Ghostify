package xyz.botolog.ghostify.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.player.core.PlayerQueueBuilder
import xyz.botolog.ghostify.player.core.Song
import xyz.botolog.ghostify.player.core.SongStatus
import java.io.File
import java.nio.file.Files

class PlayerControllerLazyStartTest {

    private lateinit var exoPlayer: ExoPlayer
    private lateinit var controller: PlayerController
    private lateinit var scope: CoroutineScope
    private lateinit var mediaItems: MutableList<MediaItem>
    private var currentIndex = 0
    private var startIndexApplied = -1
    private lateinit var tempRoot: File
    private val songs = mutableListOf<Song>()

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        tempRoot = Files.createTempDirectory("lazy-controller-test").toFile()
        songs.clear()
        repeat(450) { index ->
            val id = "song-${index.toString().padStart(3, '0')}"
            val file = File(tempRoot, "$id.mp3")
            file.writeBytes(byteArrayOf(1, 2, 3))
            songs += Song(
                id = id,
                title = "Title $id",
                artists = "Artist",
                album = "Album",
                durationMs = 180_000L,
                filePath = file.absolutePath,
                status = SongStatus.DOWNLOADED,
            )
        }

        mediaItems = mutableListOf()
        currentIndex = 0
        startIndexApplied = -1
        exoPlayer = mockk(relaxed = true)
        every { exoPlayer.currentMediaItem } answers { mediaItems.getOrNull(currentIndex) }
        every { exoPlayer.currentMediaItemIndex } answers { currentIndex }
        every { exoPlayer.getMediaItemAt(any()) } answers { mediaItems[firstArg()] }
        every { exoPlayer.currentPosition } returns 0L
        every { exoPlayer.isPlaying } returns true
        every { exoPlayer.playWhenReady } returns true
        every { exoPlayer.isLoading } returns false
        every { exoPlayer.mediaItemCount } answers { mediaItems.size }
        every { exoPlayer.playbackState } returns Player.STATE_READY
        every { exoPlayer.duration } returns 180_000L
        every { exoPlayer.mediaMetadata } answers {
            mediaItems.getOrNull(currentIndex)?.mediaMetadata ?: MediaItem.Builder().build().mediaMetadata
        }
        every { exoPlayer.repeatMode } returns Player.REPEAT_MODE_OFF
        every { exoPlayer.shuffleModeEnabled } returns false
        every { exoPlayer.volume } returns 1f
        every { exoPlayer.play() } returns Unit
        every { exoPlayer.pause() } returns Unit
        every { exoPlayer.setMediaItems(any<List<MediaItem>>(), any<Int>(), any<Long>()) } answers {
            mediaItems = firstArg<List<MediaItem>>().toMutableList()
            currentIndex = secondArg()
            startIndexApplied = secondArg()
        }
        every { exoPlayer.addMediaItems(any<List<MediaItem>>()) } answers {
            mediaItems.addAll(firstArg())
        }
        every { exoPlayer.replaceMediaItem(any<Int>(), any()) } answers {
            mediaItems[firstArg<Int>()] = secondArg()
        }
        every { exoPlayer.seekTo(any<Int>(), any<Long>()) } answers {
            currentIndex = firstArg()
        }

        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val constructor = PlayerController::class.java.declaredConstructors
            .first { it.parameterCount == 8 }
            .apply { isAccessible = true }
        controller = constructor.newInstance(
            mockk<Context>(relaxed = true),
            exoPlayer,
            mockk<PlayerQueueBuilder>(relaxed = true),
            ArtworkExtractor { null },
            null,
            scope,
            null,
            flowOf(true),
        ) as PlayerController
        controller.startPlaybackService = {}
    }

    @After
    fun tearDown() {
        controller.release()
        tempRoot.deleteRecursively()
        Dispatchers.resetMain()
    }

    @Test
    fun tappingSongPastInitialBatchStartsThatSongInsteadOfFirst() {
        val targetId = "song-212"
        controller.playPlaylistLazy(
            initialBatch = songs.take(200),
            startSongId = targetId,
            playlistId = "p1",
            loadMore = { offset ->
                if (offset >= songs.size) emptyList() else songs.drop(offset).take(200)
            },
        )

        awaitCondition("lazy queue applied") { startIndexApplied >= 0 }
        assertEquals(targetId, exoPlayer.currentMediaItem?.mediaId)
        assertEquals(targetId, mediaItems.getOrNull(startIndexApplied)?.mediaId)
        assertEquals(212, startIndexApplied)

        // The rest of the playlist keeps backfilling after the selected page.
        awaitCondition("backfill completes") { controller.queueManager.size == songs.size }
        assertTrue(mediaItems.size == songs.size)
        assertEquals(songs.map { it.id }, controller.queueManager.queue.map { it.songId })
    }

    private fun awaitCondition(what: String, timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }
}
