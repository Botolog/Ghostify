package xyz.botolog.ghostify.ui.viewmodel

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.data.repo.DeletePlaylistUseCase
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.download.DownloadManager
import xyz.botolog.ghostify.mstream.MStreamBatchSyncResult
import xyz.botolog.ghostify.mstream.MStreamRestoreResult
import xyz.botolog.ghostify.mstream.MStreamServerPlaylistInfo
import xyz.botolog.ghostify.mstream.MStreamSession
import xyz.botolog.ghostify.mstream.MStreamSyncController
import xyz.botolog.ghostify.mstream.MStreamSyncOutcome

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelMStreamTest {

    private lateinit var repo: PlaylistRepository
    private lateinit var downloads: DownloadManager
    private lateinit var deletion: DeletePlaylistUseCase
    private lateinit var settings: SettingsRepository
    private lateinit var controller: FakeController

    @Before
    fun setUp() {
        repo = mockk()
        every { repo.observePlaylists() } returns flowOf(emptyList())
        downloads = mockk(relaxed = true)
        deletion = mockk(relaxed = true)
        settings = mockk()
        coEvery { settings.getMStreamEnabled() } returns true
        coEvery { settings.getMStreamUrl() } returns "https://music.example.com"
        coEvery { settings.getMStreamUsername() } returns "alice"
        controller = FakeController()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun loadsOnlyUnlinkedServerPlaylistsWhenEnabled() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.listed = listOf(
            MStreamServerPlaylistInfo("Road", alreadyInLibrary = false),
            MStreamServerPlaylistInfo("Local copy", alreadyInLibrary = true),
        )
        val viewModel = createViewModel()

        advanceUntilIdle()

        val state = viewModel.state.value
        assertTrue(state.serverPlaylistsEnabled)
        assertFalse(state.serverPlaylistsLoading)
        assertEquals(listOf("Road"), state.serverPlaylists.map { it.name })
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun disabledSyncHidesTheServerSection() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        coEvery { settings.getMStreamEnabled() } returns false
        val viewModel = createViewModel()

        advanceUntilIdle()

        assertFalse(viewModel.state.value.serverPlaylistsEnabled)
        assertTrue(viewModel.state.value.serverPlaylists.isEmpty())
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun restorePreparesRowsQueuesDownloadsAndOpensPlaylist() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.listed = listOf(MStreamServerPlaylistInfo("Road", alreadyInLibrary = false))
        controller.prepared = MStreamRestoreResult(
            playlistId = "p1",
            playlistName = "Road",
            alreadyInLibrary = false,
            totalTracks = 3,
            downloadedTracks = 0,
            failedTracks = 0,
        )
        val viewModel = createViewModel()
        advanceUntilIdle()

        viewModel.restoreServerPlaylist("Road")
        advanceUntilIdle()

        verify(exactly = 1) { downloads.downloadAll("p1") }
        assertEquals(listOf("p1"), controller.enqueuedSyncCalls)
        assertFalse(viewModel.state.value.serverPlaylists.any { it.name == "Road" })
        viewModel.clear()
        advanceUntilIdle()
    }

    private fun TestScope.createViewModel() = LibraryViewModel(
        repo = repo,
        downloads = downloads,
        deletion = deletion,
        settings = settings,
        mstreamSync = controller,
        backgroundDispatcher = StandardTestDispatcher(testScheduler),
    )

    private class FakeController : MStreamSyncController {
        var listed: List<MStreamServerPlaylistInfo> = emptyList()
        val enqueuedSyncCalls = ArrayList<String>()
        var prepared = MStreamRestoreResult(
            playlistId = "p1",
            playlistName = "Road",
            alreadyInLibrary = false,
            totalTracks = 0,
            downloadedTracks = 0,
            failedTracks = 0,
        )

        override suspend fun testConnection(
            baseUrl: String,
            username: String,
            credential: String,
        ): MStreamSession = MStreamSession(emptyList())

        override suspend fun syncPlaylist(playlistId: String): MStreamSyncOutcome =
            MStreamSyncOutcome.Disabled

        override suspend fun syncAllPlaylists(): MStreamBatchSyncResult = MStreamBatchSyncResult()

        override suspend fun listPlaylists(): List<MStreamServerPlaylistInfo> = listed

        override suspend fun restorePlaylist(name: String): MStreamRestoreResult = prepared

        override suspend fun enqueuePlaylistSync(playlistId: String) {
            enqueuedSyncCalls += playlistId
        }

        override suspend fun prepareRestorePlaylist(name: String): MStreamRestoreResult {
            listed = listed.filterNot { it.name == name }
            return prepared
        }
    }
}
