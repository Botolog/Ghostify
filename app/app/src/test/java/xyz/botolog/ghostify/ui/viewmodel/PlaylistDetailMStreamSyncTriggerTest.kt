package xyz.botolog.ghostify.ui.viewmodel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.data.db.entity.PlaylistEntity
import xyz.botolog.ghostify.data.model.PlaylistOrigin
import xyz.botolog.ghostify.data.repo.DeletePlaylistUseCase
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.data.repo.SongRepository
import xyz.botolog.ghostify.download.DownloadManager
import xyz.botolog.ghostify.download.DownloadProgressCalculator
import xyz.botolog.ghostify.mstream.MStreamBatchSyncResult
import xyz.botolog.ghostify.mstream.MStreamRestoreResult
import xyz.botolog.ghostify.mstream.MStreamServerPlaylistInfo
import xyz.botolog.ghostify.mstream.MStreamSession
import xyz.botolog.ghostify.mstream.MStreamSyncController
import xyz.botolog.ghostify.mstream.MStreamSyncOutcome
import xyz.botolog.ghostify.player.PlayerController
import xyz.botolog.ghostify.sync.SyncResult
import xyz.botolog.ghostify.sync.SyncUseCase

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistDetailMStreamSyncTriggerTest {

    private lateinit var repo: PlaylistRepository
    private lateinit var songRepo: SongRepository
    private lateinit var downloads: DownloadManager
    private lateinit var syncer: SyncUseCase
    private lateinit var player: PlayerController
    private lateinit var deletion: DeletePlaylistUseCase
    private lateinit var settings: SettingsRepository
    private lateinit var controller: FakeController
    private lateinit var viewModel: PlaylistDetailViewModel

    private var playlist = PlaylistEntity(
        id = PLAYLIST_ID,
        spotifyId = "spotify-1",
        name = "Road",
        trackCount = 1,
    )
    private var syncResult = SyncResult(0, 0, 0, 0, 0)

    @Before
    fun setUp() {
        repo = mockk(relaxed = true)
        every { repo.observePlaylist(PLAYLIST_ID) } answers { flowOf(playlist) }
        every { repo.observeSongs(PLAYLIST_ID) } returns flowOf(emptyList())
        coEvery { repo.getPlaylist(PLAYLIST_ID) } answers { playlist }
        songRepo = mockk(relaxed = true)
        downloads = mockk(relaxed = true)
        every { downloads.observeProgress(PLAYLIST_ID) } returns flowOf(
            DownloadProgressCalculator.fromSongs(PLAYLIST_ID, emptyList()),
        )
        every { downloads.downloadAll(PLAYLIST_ID) } returns true
        syncer = mockk(relaxed = true)
        coEvery { syncer.syncPlaylist(PLAYLIST_ID) } answers { syncResult }
        player = mockk(relaxed = true)
        deletion = mockk(relaxed = true)
        settings = mockk(relaxed = true)
        every { settings.observeHideFailedSongs() } returns flowOf(false)
        controller = FakeController()
    }

    @After
    fun tearDown() {
        if (::viewModel.isInitialized) viewModel.clear()
        Dispatchers.resetMain()
    }

    private fun createViewModel(): PlaylistDetailViewModel = PlaylistDetailViewModel(
        playlistId = PLAYLIST_ID,
        repo = repo,
        songRepo = songRepo,
        downloads = downloads,
        syncer = syncer,
        player = player,
        deletion = deletion,
        mstreamSync = controller,
        settings = settings,
    )

    @Test
    fun downloadButtonQueuesPendingSyncAndStartsDownload() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        viewModel = createViewModel()

        viewModel.downloadAll()
        advanceUntilIdle()

        assertEquals(listOf(PLAYLIST_ID), controller.enqueued)
        verify(exactly = 1) { downloads.downloadAll(PLAYLIST_ID) }
        assertEquals(0, controller.syncPlaylistCalls)
    }

    @Test
    fun syncButtonWithoutDownloadsSyncsImmediatelyAfterPlaylistSync() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        syncResult = SyncResult(added = 0, removed = 0, requeued = 0, metadataUpdated = 0, filesDeleted = 0)
        viewModel = createViewModel()

        viewModel.sync()
        advanceUntilIdle()

        assertEquals(1, controller.syncPlaylistCalls)
        verify(exactly = 0) { downloads.downloadAll(PLAYLIST_ID) }
    }

    @Test
    fun syncButtonWithNewDownloadsDefersMStreamSyncUntilDownloadFinishes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        syncResult = SyncResult(added = 2, removed = 0, requeued = 0, metadataUpdated = 0, filesDeleted = 0)
        viewModel = createViewModel()

        viewModel.sync()
        advanceUntilIdle()

        assertEquals(listOf(PLAYLIST_ID), controller.enqueued)
        assertEquals(0, controller.syncPlaylistCalls)
        verify(exactly = 1) { downloads.downloadAll(PLAYLIST_ID) }
    }

    @Test
    fun editingPlaylistDoesNotTriggerAutomaticMStreamSync() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        viewModel = createViewModel()

        viewModel.reorderSong("s1", 0)
        viewModel.renamePlaylist("New name")
        viewModel.deleteSong("s1")
        advanceUntilIdle()

        assertEquals(0, controller.syncPlaylistCalls)
        assertEquals(0, controller.enqueued.size)
    }

    @Test
    fun restoredPlaylistSyncQueuesUploadAfterFallbackDownloads() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        playlist = playlist.copy(origin = PlaylistOrigin.MSTREAM, mstreamPlaylistName = "Road")
        coEvery { repo.getSongs(PLAYLIST_ID) } returns listOf(
            xyz.botolog.ghostify.data.db.entity.SongEntity(
                id = "s1",
                playlistId = PLAYLIST_ID,
                spotifyId = "sp",
                title = "One",
                artists = "Artist",
                status = xyz.botolog.ghostify.data.model.SongStatus.PENDING,
                mstreamFilepath = "Music/Ghostify/Road/one.mp3",
            ),
        )
        viewModel = createViewModel()

        viewModel.sync()
        advanceUntilIdle()

        assertEquals(1, controller.syncPlaylistCalls)
        assertEquals(listOf(PLAYLIST_ID), controller.enqueued)
        verify(exactly = 1) { downloads.downloadAll(PLAYLIST_ID) }
    }

    private class FakeController : MStreamSyncController {
        var syncPlaylistCalls = 0
        val enqueued = ArrayList<String>()

        override suspend fun testConnection(baseUrl: String, username: String, credential: String) =
            MStreamSession(emptyList())

        override suspend fun syncPlaylist(playlistId: String): MStreamSyncOutcome {
            syncPlaylistCalls++
            return MStreamSyncOutcome.Success("Road", 0, 0)
        }

        override suspend fun syncAllPlaylists(): MStreamBatchSyncResult = MStreamBatchSyncResult()

        override suspend fun listPlaylists(): List<MStreamServerPlaylistInfo> = emptyList()

        override suspend fun restorePlaylist(name: String): MStreamRestoreResult =
            MStreamRestoreResult("p1", name, false, 0, 0, 0)

        override suspend fun enqueuePlaylistSync(playlistId: String) {
            enqueued += playlistId
        }
    }

    private companion object {
        const val PLAYLIST_ID = "playlist-1"
    }
}
