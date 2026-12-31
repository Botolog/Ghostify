package xyz.botolog.ghostify.ui.viewmodel

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.data.db.dao.SongDao
import xyz.botolog.ghostify.data.db.entity.SongEntity
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.download.DownloadManager
import xyz.botolog.ghostify.lyrics.LyricsAlignmentEngine
import xyz.botolog.ghostify.player.PlayerController
import xyz.botolog.ghostify.player.core.CurrentItem
import xyz.botolog.ghostify.player.core.PlayerUiState as CorePlayerUiState
import xyz.botolog.ghostify.player.core.QueueItem as CoreQueueItem
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelAlignLyricsTest {

    private lateinit var player: PlayerController
    private lateinit var songDao: SongDao
    private lateinit var downloads: DownloadManager
    private lateinit var viewModel: PlayerViewModel

    private val coreState = MutableStateFlow(
        CorePlayerUiState(
            currentItem = CurrentItem(
                mediaId = SONG_ID,
                title = "Title",
                artist = "Artist",
                album = null,
                artworkBytes = null,
            ),
            currentQueueIndex = 0,
            queue = listOf(
                CoreQueueItem(
                    songId = SONG_ID,
                    title = "Title",
                    artist = "Artist",
                    album = null,
                    durationMs = 180_000L,
                    filePath = AUDIO_PATH,
                    indexInQueue = 0,
                ),
            ),
            hasQueue = true,
        ),
    )

    private var engineCalls = 0
    private var capturedPath: String? = null
    private var capturedLyrics: String? = null
    private var engineResult: String? = ALIGNED_LYRICS
    private var engineFailure: Exception? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        player = mockk(relaxed = true)
        every { player.state } returns coreState
        songDao = mockk(relaxed = true)
        every { songDao.observeLyricsById(any()) } returns flowOf(ORIGINAL_LYRICS)
        every { songDao.observeById(any()) } returns flowOf(songEntity())
        coEvery { songDao.getById(SONG_ID) } returns songEntity()
        downloads = mockk(relaxed = true)
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.observeShowQueueCovers() } returns flowOf(true)
        val engine = object : LyricsAlignmentEngine {
            override suspend fun align(audioPath: String, lyrics: String): String {
                engineCalls++
                capturedPath = audioPath
                capturedLyrics = lyrics
                engineFailure?.let { throw it }
                return engineResult ?: error("engineResult not configured")
            }
        }
        viewModel = PlayerViewModel(
            player,
            songDao,
            downloads,
            settings,
            mockk<PlaylistRepository>(relaxed = true),
            engine,
        )
    }

    @After
    fun tearDown() {
        if (::viewModel.isInitialized) viewModel.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun aligningRunsTheModelAndPersistsTheEditedLyrics() = runTest {
        advanceUntilIdle()
        val results = mutableListOf<Boolean>()

        viewModel.alignLyrics { results.add(it) }
        advanceUntilIdle()

        assertEquals(listOf(true), results)
        assertEquals(1, engineCalls)
        assertEquals(AUDIO_PATH, capturedPath)
        assertEquals(ORIGINAL_LYRICS, capturedLyrics)
        coVerify(exactly = 1) { downloads.updateLyricsForSong(SONG_ID, ALIGNED_LYRICS) }
        coVerify(exactly = 1) { downloads.markLyricsEdited(SONG_ID) }
    }

    @Test
    fun aFailedAlignmentReportsFailureWithoutTouchingStoredLyrics() = runTest {
        advanceUntilIdle()
        engineFailure = IOException("model failed")
        val results = mutableListOf<Boolean>()

        viewModel.alignLyrics { results.add(it) }
        advanceUntilIdle()

        assertEquals(listOf(false), results)
        assertEquals(1, engineCalls)
        coVerify(exactly = 0) { downloads.updateLyricsForSong(any(), any()) }
        coVerify(exactly = 0) { downloads.markLyricsEdited(any()) }
    }

    @Test
    fun aSongWithoutLyricsOrAudioIsRejectedBeforeDecoding() = runTest {
        advanceUntilIdle()
        coEvery { songDao.getById(SONG_ID) } returns songEntity(filePath = null)
        val results = mutableListOf<Boolean>()

        viewModel.alignLyrics { results.add(it) }
        advanceUntilIdle()

        assertEquals(listOf(false), results)
        assertEquals(0, engineCalls)
        coVerify(exactly = 0) { downloads.updateLyricsForSong(any(), any()) }
    }

    @Test
    fun noCurrentSongReportsFailureImmediately() = runTest {
        // A fresh ViewModel whose player has no current queue item yet.
        coreState.value = CorePlayerUiState()
        advanceUntilIdle()
        val results = mutableListOf<Boolean>()

        viewModel.alignLyrics { results.add(it) }

        assertEquals(listOf(false), results)
        assertEquals(0, engineCalls)
        coVerify(exactly = 0) { downloads.updateLyricsForSong(any(), any()) }
    }

    private fun songEntity(filePath: String? = AUDIO_PATH) = SongEntity(
        id = SONG_ID,
        playlistId = "playlist-1",
        spotifyId = "spotify-1",
        title = "Title",
        artists = "Artist",
        filePath = filePath,
        lyrics = ORIGINAL_LYRICS,
        lyricsSource = "synced",
    )

    private companion object {
        const val SONG_ID = "song-1"
        const val AUDIO_PATH = "/music/song-1.mp3"
        const val ORIGINAL_LYRICS = "[00:01.00]First line\n[00:05.00]Second line"
        const val ALIGNED_LYRICS = "[00:01.23]First line\n[00:04.87]Second line"
    }
}
