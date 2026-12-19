package xyz.botolog.ghostify.ui.viewmodel

import android.content.Context
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.data.repo.SongRepository
import xyz.botolog.ghostify.file.MusicStore
import xyz.botolog.ghostify.mstream.InMemoryMStreamCredentialStore
import xyz.botolog.ghostify.mstream.MStreamBatchSyncResult
import xyz.botolog.ghostify.mstream.MStreamErrorKind
import xyz.botolog.ghostify.mstream.MStreamException
import xyz.botolog.ghostify.mstream.MStreamRestoreResult
import xyz.botolog.ghostify.mstream.MStreamServerPlaylistInfo
import xyz.botolog.ghostify.mstream.MStreamSession
import xyz.botolog.ghostify.mstream.MStreamSyncController
import xyz.botolog.ghostify.mstream.MStreamSyncOutcome
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelMStreamTest {

    private lateinit var context: Context
    private lateinit var settings: SettingsRepository
    private lateinit var playlistRepo: PlaylistRepository
    private lateinit var songRepo: SongRepository
    private lateinit var musicStore: MusicStore
    private lateinit var credentials: InMemoryMStreamCredentialStore
    private lateinit var controller: FakeController

    private val urlFlow = MutableStateFlow("https://music.example.com")
    private val usernameFlow = MutableStateFlow("alice")
    private val enabledFlow = MutableStateFlow(false)
    private val libraryFlow = MutableStateFlow("")

    @Before
    fun setUp() {
        val tmp = File(System.getProperty("java.io.tmpdir") ?: "/tmp")

        context = mockk(relaxed = true)
        every { context.getExternalFilesDir(null) } returns tmp
        every { context.filesDir } returns tmp
        every { context.cacheDir } returns tmp

        settings = mockk()
        every { settings.observeBitrate() } returns flowOf("320")
        every { settings.observeConcurrency() } returns flowOf(1)
        every { settings.observeAutoDownload() } returns flowOf(false)
        every { settings.observeStorageDir() } returns flowOf("ghostify")
        every { settings.observeLandscapeControlsSide() } returns flowOf("left")
        every { settings.observeShowQueueCovers() } returns flowOf(true)
        every { settings.observeHideFailedSongs() } returns flowOf(false)
        every { settings.observeLoopPlaylists() } returns flowOf(true)
        every { settings.observeFullPlayerLayout() } returns flowOf("normal")
        every { settings.observeIncludePreReleaseUpdates() } returns flowOf(false)
        every { settings.observeAppScale() } returns flowOf(1.0f)
        every { settings.observeMStreamUrl() } returns urlFlow
        every { settings.observeMStreamUsername() } returns usernameFlow
        every { settings.observeMStreamEnabled() } returns enabledFlow
        every { settings.observeMStreamLibrary() } returns libraryFlow
        coEvery { settings.getStorageDir() } returns "ghostify"
        coEvery { settings.setMStreamUrl(any()) } returns Unit
        coEvery { settings.setMStreamUsername(any()) } returns Unit
        coEvery { settings.setMStreamEnabled(any()) } returns Unit
        coEvery { settings.setMStreamLibrary(any()) } returns Unit

        playlistRepo = mockk()
        every { playlistRepo.observePlaylists() } returns flowOf(emptyList())
        songRepo = mockk(relaxed = true)
        musicStore = mockk(relaxed = true)
        every { musicStore.orphanFiles(any()) } returns emptyList()
        credentials = InMemoryMStreamCredentialStore()
        controller = FakeController()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun TestScope.createViewModel(): SettingsViewModel = SettingsViewModel(
        context = context,
        settings = settings,
        playlistRepo = playlistRepo,
        songRepo = songRepo,
        musicStore = musicStore,
        ioDispatcher = StandardTestDispatcher(testScheduler),
        mstreamCredentials = credentials,
        mstreamSync = controller,
    )

    @Test
    fun settingsFlowPopulatesMStreamFieldsAndActionsPersist() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        libraryFlow.value = "Music"
        val viewModel = createViewModel()

        val initial = viewModel.state.value
        assertEquals("https://music.example.com", initial.mstreamServerUrl)
        assertEquals("alice", initial.mstreamUsername)
        assertEquals("Music", initial.mstreamSelectedLibrary)
        assertFalse(initial.mstreamEnabled)
        assertFalse(initial.mstreamHasCredential)

        viewModel.setMStreamUrl("https://new.example.com")
        viewModel.setMStreamUsername("bob")
        viewModel.setMStreamLibrary("Archive")
        advanceUntilIdle()

        coVerify { settings.setMStreamUrl("https://new.example.com") }
        coVerify { settings.setMStreamUsername("bob") }
        coVerify { settings.setMStreamLibrary("Archive") }
        assertEquals("Archive", viewModel.state.value.mstreamSelectedLibrary)

        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun credentialIsStoredSecurelyAndNeverExposedInUiState() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = createViewModel()

        viewModel.setMStreamCredential("s3cret-value")
        advanceUntilIdle()

        assertEquals("s3cret-value", credentials.readCredential())
        assertTrue(viewModel.state.value.mstreamHasCredential)
        assertFalse(viewModel.state.value.toString().contains("s3cret-value"))

        viewModel.setMStreamCredential("")
        advanceUntilIdle()

        assertFalse(credentials.hasCredential())
        assertFalse(viewModel.state.value.mstreamHasCredential)
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun enablingSyncRequiresUrlUsernameAndCredential() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = createViewModel()

        viewModel.setMStreamEnabled(true)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.mstreamEnabled)
        assertTrue(viewModel.state.value.mstreamTestMessage!!.contains("before enabling"))
        coVerify(exactly = 0) { settings.setMStreamEnabled(true) }

        credentials.writeCredential("s3cret-value")
        viewModel.setMStreamCredential("s3cret-value")
        viewModel.setMStreamEnabled(true)
        advanceUntilIdle()

        coVerify(exactly = 1) { settings.setMStreamEnabled(true) }
        assertEquals(1, controller.enqueueAllCalls)
        assertEquals(1, controller.startPendingCalls)

        viewModel.setMStreamEnabled(false)
        advanceUntilIdle()

        coVerify(exactly = 1) { settings.setMStreamEnabled(false) }
        assertEquals(1, controller.clearPendingCalls)
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun authenticateSavesAccountLoadsPlaylistsAndClosesAuthState() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.testConnectionHandler = { _, _, _ ->
            MStreamSession(vpaths = listOf("Music", "Archive"))
        }
        controller.listHandler = {
            listOf(MStreamServerPlaylistInfo("Road", alreadyInLibrary = false))
        }
        val viewModel = createViewModel()

        viewModel.authenticateMStream("https://music.example.com/", "alice", "s3cret-value")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertTrue(state.mstreamHasCredential)
        assertTrue(state.mstreamTestSuccess)
        assertFalse(state.mstreamTesting)
        assertEquals("https://music.example.com", state.mstreamServerUrl)
        assertEquals("alice", state.mstreamUsername)
        assertEquals(listOf("Music", "Archive"), state.mstreamLibraries)
        assertEquals("Music", state.mstreamSelectedLibrary)
        assertEquals(listOf("Road"), state.mstreamServerPlaylists.map { it.name })
        assertEquals("s3cret-value", credentials.readCredential())
        coVerify { settings.setMStreamUrl("https://music.example.com") }
        coVerify { settings.setMStreamUsername("alice") }
        coVerify { settings.setMStreamLibrary("Music") }
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun logoutClearsCredentialDisablesSyncAndClearsServerState() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        credentials.writeCredential("s3cret-value")
        controller.listHandler = {
            listOf(MStreamServerPlaylistInfo("Road", alreadyInLibrary = false))
        }
        val viewModel = createViewModel()
        viewModel.loadMStreamServerPlaylists()
        advanceUntilIdle()

        viewModel.logoutMStream()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertFalse(credentials.hasCredential())
        assertFalse(state.mstreamHasCredential)
        assertFalse(state.mstreamEnabled)
        assertTrue(state.mstreamLibraries.isEmpty())
        assertTrue(state.mstreamServerPlaylists.isEmpty())
        coVerify { settings.setMStreamEnabled(false) }
        assertEquals(1, controller.clearPendingCalls)
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun testConnectionSuccessSelectsFirstLibraryAndReportsCount() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        credentials.writeCredential("s3cret-value")
        controller.testConnectionHandler = { _, _, _ ->
            MStreamSession(vpaths = listOf("Music", "Archive"))
        }
        val viewModel = createViewModel()

        viewModel.testMStreamConnection()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertEquals(
            Triple("https://music.example.com", "alice", "s3cret-value"),
            controller.lastTestConnection,
        )
        assertFalse(state.mstreamTesting)
        assertTrue(state.mstreamTestSuccess)
        assertEquals(listOf("Music", "Archive"), state.mstreamLibraries)
        assertEquals("Music", state.mstreamSelectedLibrary)
        assertEquals("Connected. Found 2 libraries.", state.mstreamTestMessage)
        coVerify { settings.setMStreamLibrary("Music") }
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun testConnectionWarnsWhenUploadsAreDisabled() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        credentials.writeCredential("s3cret-value")
        controller.testConnectionHandler = { _, _, _ ->
            MStreamSession(vpaths = listOf("Music"), uploadsAllowed = false)
        }
        val viewModel = createViewModel()

        viewModel.testMStreamConnection()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertFalse(state.mstreamTesting)
        assertFalse(state.mstreamTestSuccess)
        assertEquals(listOf("Music"), state.mstreamLibraries)
        assertTrue(state.mstreamTestMessage!!.contains("Uploads are disabled"))
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun testConnectionFailureReportsReadableErrorAndKeepsLibrariesEmpty() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        credentials.writeCredential("s3cret-value")
        controller.testConnectionHandler = { _, _, _ ->
            throw MStreamException(MStreamErrorKind.UNAUTHORIZED, "Login failed. Check your mStream username and password.")
        }
        val viewModel = createViewModel()

        viewModel.testMStreamConnection()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertFalse(state.mstreamTesting)
        assertFalse(state.mstreamTestSuccess)
        assertEquals("Login failed. Check your mStream username and password.", state.mstreamTestMessage)
        assertTrue(state.mstreamLibraries.isEmpty())
        coVerify(exactly = 0) { settings.setMStreamLibrary(any()) }
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun syncNowReportsSummaryAndFailures() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.syncAllHandler = {
            MStreamBatchSyncResult(
                playlistsSynced = 2,
                tracksUploaded = 3,
                failures = listOf("B: offline"),
            )
        }
        val viewModel = createViewModel()

        viewModel.syncMStreamNow()
        advanceUntilIdle()

        val state = viewModel.state.value
        assertFalse(state.mstreamSyncing)
        assertEquals(
            "Synced 2 playlists, uploaded 3 tracks. Failed: B: offline",
            state.mstreamSyncMessage,
        )
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun syncNowWithNoLocalPlaylistsPointsAtRestore() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.syncAllHandler = { MStreamBatchSyncResult() }
        val viewModel = createViewModel()

        viewModel.syncMStreamNow()
        advanceUntilIdle()

        assertEquals(
            "No local playlists to sync. Use Restore from server to bring playlists back.",
            viewModel.state.value.mstreamSyncMessage,
        )
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun syncNowReportsTypedError() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.syncAllHandler = {
            throw MStreamException(MStreamErrorKind.NETWORK, "Could not reach the mStream server.")
        }
        val viewModel = createViewModel()

        viewModel.syncMStreamNow()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.mstreamSyncing)
        assertEquals("Could not reach the mStream server.", viewModel.state.value.mstreamSyncMessage)
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun loadAndRestoreServerPlaylistsUpdatesStateAndRefreshesList() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        var listed = listOf(
            MStreamServerPlaylistInfo("Road", alreadyInLibrary = false),
            MStreamServerPlaylistInfo("Chill", alreadyInLibrary = false),
        )
        controller.listHandler = { listed }
        controller.restoreHandler = { name ->
            listed = listed.map {
                if (it.name == name) it.copy(alreadyInLibrary = true) else it
            }
            MStreamRestoreResult(
                playlistId = "p1",
                playlistName = name,
                alreadyInLibrary = false,
                totalTracks = 2,
                downloadedTracks = 1,
                failedTracks = 1,
            )
        }
        val viewModel = createViewModel()

        viewModel.loadMStreamServerPlaylists()
        advanceUntilIdle()
        assertEquals(listed, viewModel.state.value.mstreamServerPlaylists)
        assertFalse(viewModel.state.value.mstreamLoadingPlaylists)

        viewModel.restoreMStreamPlaylist("Road")
        advanceUntilIdle()

        val state = viewModel.state.value
        assertNull(state.mstreamRestoringPlaylist)
        assertEquals(listOf("Road"), controller.restoredCalls)
        assertEquals("Restored 'Road' (2 tracks, 1 downloaded, 1 failed).", state.mstreamRestoreMessage)
        assertTrue(state.mstreamServerPlaylists.first { it.name == "Road" }.alreadyInLibrary)
        viewModel.clear()
        advanceUntilIdle()
    }

    @Test
    fun restoreAndLoadErrorsAreSurfaced() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        controller.listHandler = {
            throw MStreamException(MStreamErrorKind.NOT_CONFIGURED, "Configure the mStream server first.")
        }
        controller.restoreHandler = {
            throw MStreamException(MStreamErrorKind.NOT_FOUND, "Server playlist not found.")
        }
        val viewModel = createViewModel()

        viewModel.loadMStreamServerPlaylists()
        advanceUntilIdle()
        assertEquals("Configure the mStream server first.", viewModel.state.value.mstreamRestoreMessage)
        assertFalse(viewModel.state.value.mstreamLoadingPlaylists)

        viewModel.restoreMStreamPlaylist("Road")
        advanceUntilIdle()
        assertNull(viewModel.state.value.mstreamRestoringPlaylist)
        assertEquals("Server playlist not found.", viewModel.state.value.mstreamRestoreMessage)
        viewModel.clear()
        advanceUntilIdle()
    }

    private class FakeController : MStreamSyncController {
        var testConnectionHandler: suspend (String, String, String) -> MStreamSession =
            { _, _, _ -> MStreamSession(emptyList()) }
        var syncAllHandler: suspend () -> MStreamBatchSyncResult =
            { MStreamBatchSyncResult() }
        var listHandler: suspend () -> List<MStreamServerPlaylistInfo> =
            { emptyList() }
        var restoreHandler: suspend (String) -> MStreamRestoreResult =
            { name ->
                MStreamRestoreResult(
                    playlistId = "p",
                    playlistName = name,
                    alreadyInLibrary = false,
                    totalTracks = 0,
                    downloadedTracks = 0,
                    failedTracks = 0,
                )
            }

        var lastTestConnection: Triple<String, String, String>? = null
        val restoredCalls = ArrayList<String>()
        var enqueueAllCalls = 0
        var startPendingCalls = 0
        var clearPendingCalls = 0

        override suspend fun testConnection(
            baseUrl: String,
            username: String,
            credential: String,
        ): MStreamSession {
            lastTestConnection = Triple(baseUrl, username, credential)
            return testConnectionHandler(baseUrl, username, credential)
        }

        override suspend fun syncPlaylist(playlistId: String): MStreamSyncOutcome =
            MStreamSyncOutcome.Disabled

        override suspend fun syncAllPlaylists(): MStreamBatchSyncResult = syncAllHandler()

        override suspend fun listPlaylists(): List<MStreamServerPlaylistInfo> = listHandler()

        override suspend fun enqueueAllPlaylistsSync() {
            enqueueAllCalls++
        }

        override fun startPendingSyncInBackground() {
            startPendingCalls++
        }

        override suspend fun clearPendingSync() {
            clearPendingCalls++
        }

        override suspend fun restorePlaylist(name: String): MStreamRestoreResult {
            restoredCalls += name
            return restoreHandler(name)
        }
    }
}
