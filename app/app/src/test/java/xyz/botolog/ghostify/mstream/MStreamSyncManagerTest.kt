package xyz.botolog.ghostify.mstream

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.data.db.TransactionRunner
import xyz.botolog.ghostify.data.db.dao.PlaylistDao
import xyz.botolog.ghostify.data.db.dao.SongDao
import xyz.botolog.ghostify.data.db.entity.PlaylistEntity
import xyz.botolog.ghostify.data.db.entity.SongEntity
import xyz.botolog.ghostify.data.model.PlaylistOrigin
import xyz.botolog.ghostify.data.model.PlaylistStatus
import xyz.botolog.ghostify.data.model.SongStatus
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.file.MusicStore
import java.io.File
import java.nio.file.Files

class MStreamSyncManagerTest {

    private lateinit var settings: SettingsRepository
    private lateinit var credentialStore: InMemoryMStreamCredentialStore
    private lateinit var playlistDao: PlaylistDao
    private lateinit var songDao: SongDao
    private lateinit var transactions: TransactionRunner
    private lateinit var musicStore: MusicStore
    private lateinit var remote: FakeRemote
    private lateinit var manager: MStreamSyncManager
    private lateinit var tempRoot: File

    private val playlists = LinkedHashMap<String, PlaylistEntity>()
    private val songs = LinkedHashMap<String, SongEntity>()
    private val pendingSyncIds = LinkedHashSet<String>()
    private val playlistFlow = MutableStateFlow<List<PlaylistEntity>>(emptyList())
    private val songFlow = MutableStateFlow<List<SongEntity>>(emptyList())

    private var configUrl = "https://music.example.com"
    private var configUsername = "alice"
    private var configCredential = "s3cret"
    private var configEnabled = true
    private var configLibrary = "Music"

    private var nextId = 0

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("ghostify-mstream-test").toFile()
        musicStore = MusicStore(File(tempRoot, "music"))
        credentialStore = InMemoryMStreamCredentialStore(configCredential)
        remote = FakeRemote()
        nextId = 0

        settings = mockk()
        coEvery { settings.getMStreamUrl() } answers { configUrl }
        coEvery { settings.getMStreamUsername() } answers { configUsername }
        coEvery { settings.getMStreamEnabled() } answers { configEnabled }
        coEvery { settings.getMStreamLibrary() } answers { configLibrary }
        coEvery { settings.getMStreamPendingSyncPlaylistIds() } answers { pendingSyncIds.toList() }
        coEvery { settings.setMStreamPendingSyncPlaylistIds(any()) } answers {
            pendingSyncIds.clear()
            pendingSyncIds.addAll(firstArg<Collection<String>>())
        }

        playlistDao = mockk()
        songDao = mockk()
        transactions = object : TransactionRunner {
            override suspend fun <R> withinTransaction(block: suspend () -> R): R = block()
        }

        stubDaos()
        manager = MStreamSyncManager(
            settings = settings,
            credentialStore = credentialStore,
            playlistDao = playlistDao,
            songDao = songDao,
            transactions = transactions,
            musicStore = musicStore,
            remoteFactory = { remote },
            now = { 1234L },
            newId = { "id-" + nextId++ },
        )
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun stubDaos() {
        every { playlistDao.observeAll() } returns playlistFlow
        coEvery { playlistDao.getById(any()) } answers { playlists[firstArg()] }
        coEvery { playlistDao.insert(any()) } answers {
            val playlist = firstArg<PlaylistEntity>()
            playlists[playlist.id] = playlist
            refreshPlaylists()
        }
        coEvery { playlistDao.update(any()) } answers {
            val playlist = firstArg<PlaylistEntity>()
            playlists[playlist.id] = playlist
            refreshPlaylists()
        }
        coEvery { playlistDao.setMstreamPlaylistName(any(), any()) } answers {
            val id = firstArg<String>()
            val name = secondArg<String?>()
            playlists[id]?.let {
                playlists[id] = it.copy(mstreamPlaylistName = name)
                refreshPlaylists()
            }
        }
        coEvery { playlistDao.getByMstreamPlaylistName(any()) } answers {
            val name = firstArg<String>()
            playlists.values.firstOrNull { it.mstreamPlaylistName == name }
        }
        coEvery { playlistDao.getByMstreamPlaylistId(any()) } answers {
            val name = firstArg<String>()
            playlists.values.firstOrNull {
                it.spotifyId == name && it.origin == PlaylistOrigin.MSTREAM
            }
        }

        every { songDao.observeSongsForPlaylist(any()) } answers {
            val playlistId = firstArg<String>()
            MutableStateFlow(songsOf(playlistId))
        }
        coEvery { songDao.getSongsForPlaylist(any()) } answers { songsOf(firstArg()) }
        coEvery { songDao.insertAll(any()) } answers {
            val list = firstArg<List<SongEntity>>()
            list.forEach { songs[it.id] = it }
            refreshSongs()
        }
        coEvery { songDao.insert(any()) } answers {
            val song = firstArg<SongEntity>()
            songs[song.id] = song
            refreshSongs()
        }
        coEvery { songDao.update(any()) } answers {
            val song = firstArg<SongEntity>()
            songs[song.id] = song
            refreshSongs()
        }
        coEvery { songDao.updateMstreamFilepath(any(), any()) } answers {
            val id = firstArg<String>()
            val path = secondArg<String?>()
            songs[id]?.let {
                songs[id] = it.copy(mstreamFilepath = path)
                refreshSongs()
            }
        }
    }

    private fun refreshPlaylists() {
        playlistFlow.value = playlists.values.sortedBy { it.sortOrder }
    }

    private fun refreshSongs() {
        songFlow.value = songs.values.sortedBy { it.position }
    }

    private fun songsOf(playlistId: String): List<SongEntity> =
        songs.values.filter { it.playlistId == playlistId }.sortedBy { it.position }

    private fun addPlaylist(
        id: String,
        name: String = "Road",
        origin: PlaylistOrigin = PlaylistOrigin.SPOTIFY,
        mstreamName: String? = null,
        spotifyId: String = id,
        owner: String? = null,
    ): PlaylistEntity {
        val playlist = PlaylistEntity(
            id = id,
            spotifyId = spotifyId,
            name = name,
            owner = owner,
            trackCount = 0,
            origin = origin,
            mstreamPlaylistName = mstreamName,
        )
        playlists[id] = playlist
        refreshPlaylists()
        return playlist
    }

    private fun addSong(
        id: String,
        playlistId: String,
        title: String,
        status: SongStatus = SongStatus.DOWNLOADED,
        file: File? = null,
        position: Int = songs.count { it.value.playlistId == playlistId },
        mstreamFilepath: String? = null,
        lyrics: String? = null,
    ): File? {
        val local = file?.also { it.parentFile?.mkdirs(); it.writeBytes(byteArrayOf(1, 2, 3, 4)) }
        songs[id] = SongEntity(
            id = id,
            playlistId = playlistId,
            spotifyId = "sp-$id",
            title = title,
            artists = "Artist",
            status = status,
            filePath = local?.absolutePath,
            position = position,
            mstreamFilepath = mstreamFilepath,
            lyrics = lyrics,
        )
        refreshSongs()
        return local
    }

    private fun localFile(name: String): File = File(tempRoot, "local/$name")

    // ── testConnection ────────────────────────────────────────────────

    @Test
    fun testConnectionRejectsMissingFieldsAndInsecureUrl() = runTest {
        val missing = expectMStreamError { manager.testConnection("", "alice", "s3cret") }
        assertEquals(MStreamErrorKind.NOT_CONFIGURED, missing.kind)

        val cleartext = expectMStreamError {
            manager.testConnection("http://music.example.com", "alice", "s3cret")
        }
        assertEquals(MStreamErrorKind.INSECURE_URL, cleartext.kind)
        assertEquals(0, remote.authenticateCalls)
    }

    @Test
    fun testConnectionNormalizesUrlAndReturnsLibraries() = runTest {
        remote.authResult = MStreamSession(vpaths = listOf("Music", "Archive"))
        val captured = mutableListOf<MStreamConfig>()
        val custom = MStreamSyncManager(
            settings = settings,
            credentialStore = credentialStore,
            playlistDao = playlistDao,
            songDao = songDao,
            transactions = transactions,
            musicStore = musicStore,
            remoteFactory = { cfg ->
                captured += cfg
                remote
            },
        )

        val session = custom.testConnection("  https://music.example.com/  ", " alice ", "s3cret")

        assertEquals(listOf("Music", "Archive"), session.vpaths)
        assertEquals("https://music.example.com", captured.single().baseUrl)
        assertEquals("alice", captured.single().username)
        assertEquals("s3cret", captured.single().credential)
        assertFalse(captured.single().enabled)
    }

    @Test
    fun testConnectionReportsUploadsDisabledByServer() = runTest {
        remote.authResult = MStreamSession(vpaths = listOf("Music"))
        remote.uploadsAllowedResult = false

        val session = manager.testConnection("https://music.example.com", "alice", "s3cret")

        assertEquals(listOf("Music"), session.vpaths)
        assertFalse(session.uploadsAllowed)
        assertEquals(1, remote.uploadsAllowedCalls)
    }

    // ── syncPlaylist ──────────────────────────────────────────────────

    @Test
    fun syncPlaylistDisabledDoesNothing() = runTest {
        configEnabled = false
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))

        val outcome = manager.syncPlaylist("p1")

        assertEquals(MStreamSyncOutcome.Disabled, outcome)
        assertTrue(remote.uploaded.isEmpty())
        assertTrue(remote.saved.isEmpty())
    }

    @Test
    fun syncPlaylistNotConfiguredIsDisabledNoOp() = runTest {
        credentialStore.clear()
        addPlaylist("p1", name = "Road")

        val outcome = manager.syncPlaylist("p1")

        assertEquals(MStreamSyncOutcome.Disabled, outcome)
        assertTrue(remote.uploaded.isEmpty())
        assertTrue(remote.saved.isEmpty())
    }

    @Test
    fun syncPlaylistUploadsDownloadedAudioSavesPlaylistAndLinksRows() = runTest {
        addPlaylist("p1", name = "Road")
        val one = localFile("one.mp3")!!
        val two = localFile("two.mp3")!!
        addSong("s1", "p1", "One", file = one, position = 0)
        addSong("s2", "p1", "Pending", status = SongStatus.PENDING, position = 1)
        addSong("s3", "p1", "Two", file = two, position = 2)

        val outcome = manager.syncPlaylist("p1")

        assertTrue(outcome is MStreamSyncOutcome.Success)
        outcome as MStreamSyncOutcome.Success
        assertEquals("Road", outcome.serverPlaylistName)
        assertEquals(2, outcome.uploadedTracks)
        assertEquals(2, outcome.savedTracks)
        assertEquals(
            listOf("one.mp3" to "/Music/Ghostify/Road", "two.mp3" to "/Music/Ghostify/Road"),
            remote.uploaded,
        )
        assertEquals(
            listOf("Road" to listOf("Music/Ghostify/Road/one.mp3", "Music/Ghostify/Road/two.mp3")),
            remote.saved,
        )
        assertEquals("Road", playlists["p1"]!!.mstreamPlaylistName)
        assertEquals("Music/Ghostify/Road/one.mp3", songs["s1"]!!.mstreamFilepath)
        assertNull(songs["s2"]!!.mstreamFilepath)
        assertEquals("Music/Ghostify/Road/two.mp3", songs["s3"]!!.mstreamFilepath)

        val second = manager.syncPlaylist("p1")
        assertTrue(second is MStreamSyncOutcome.Success)
        second as MStreamSyncOutcome.Success
        assertEquals(0, second.uploadedTracks)
        assertEquals(2, second.savedTracks)
        assertEquals(2, remote.uploaded.size)
        assertEquals(2, remote.saved.size)
        assertEquals(remote.saved[0].second, remote.saved[1].second)
    }

    @Test
    fun syncPlaylistSkipsMissingFilesAndDeduplicatesServerPaths() = runTest {
        addPlaylist("p1", name = "Road")
        addSong(
            "s1",
            "p1",
            "One",
            status = SongStatus.DOWNLOADED,
            file = File(tempRoot, "does-not-exist.mp3"),
            position = 0,
        )
        File(tempRoot, "does-not-exist.mp3").delete()
        addSong(
            "s2",
            "p1",
            "Two",
            status = SongStatus.DOWNLOADED,
            file = null,
            position = 1,
            mstreamFilepath = "Music/Ghostify/shared.mp3",
        )
        addSong(
            "s3",
            "p1",
            "Three",
            status = SongStatus.PENDING,
            file = null,
            position = 2,
            mstreamFilepath = "Music/Ghostify/shared.mp3",
        )

        val outcome = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(0, outcome.uploadedTracks)
        assertEquals(1, outcome.savedTracks)
        assertEquals(listOf("Road" to listOf("Music/Ghostify/shared.mp3")), remote.saved)
        assertTrue(remote.uploaded.isEmpty())
    }

    @Test
    fun syncPlaylistResolvesLibraryFromServerWhenUnset() = runTest {
        configLibrary = ""
        remote.authResult = MStreamSession(vpaths = listOf("Vault/"))
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))

        val outcome = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals("Vault/Ghostify/Road/one.mp3", songs["s1"]!!.mstreamFilepath)
        assertEquals(listOf("one.mp3" to "/Vault/Ghostify/Road"), remote.uploaded)
        assertEquals(1, remote.authenticateCalls)
        assertEquals(1, outcome.savedTracks)
    }

    @Test
    fun syncPlaylistSanitizesFolderAndReuploadsLegacyRootPath() = runTest {
        addPlaylist("p1", name = "Road / Trip: 2026")
        addSong(
            "s1",
            "p1",
            "One",
            file = localFile("one.mp3"),
            mstreamFilepath = "Music/Ghostify/one.mp3",
        )

        val outcome = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(1, outcome.uploadedTracks)
        assertEquals(
            listOf("one.mp3" to "/Music/Ghostify/Road _ Trip_ 2026"),
            remote.uploaded,
        )
        assertEquals(
            listOf(
                "Road / Trip: 2026" to listOf("Music/Ghostify/Road _ Trip_ 2026/one.mp3"),
            ),
            remote.saved,
        )
        assertEquals("Music/Ghostify/Road _ Trip_ 2026/one.mp3", songs["s1"]!!.mstreamFilepath)
    }

    @Test
    fun syncPlaylistRenamesLinkedPlaylistWhenLocalNameChanges() = runTest {
        addPlaylist("p1", name = "Road Renamed", mstreamName = "Road")

        val outcome = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals("Road Renamed", outcome.serverPlaylistName)
        assertEquals(listOf("Road" to "Road Renamed"), remote.renamed)
        assertEquals(listOf("Road Renamed" to emptyList<String>()), remote.saved)
        assertEquals("Road Renamed", playlists["p1"]!!.mstreamPlaylistName)
    }

    @Test
    fun syncPlaylistFallsBackToOverwriteWhenRenameIsNotFound() = runTest {
        addPlaylist("p1", name = "Road Renamed", mstreamName = "Road")
        remote.renameError = MStreamException(MStreamErrorKind.NOT_FOUND, "old playlist gone", 404)

        val outcome = manager.syncPlaylist("p1")

        assertTrue(outcome is MStreamSyncOutcome.Success)
        assertEquals(listOf("Road" to "Road Renamed"), remote.renamed)
        assertEquals(listOf("Road Renamed"), remote.saved.map { it.first })
        assertEquals("Road Renamed", playlists["p1"]!!.mstreamPlaylistName)
    }

    @Test
    fun syncPlaylistFailsWithoutSavingWhenRenameIsUnauthorized() = runTest {
        addPlaylist("p1", name = "Road Renamed", mstreamName = "Road")
        remote.renameError = MStreamException(MStreamErrorKind.UNAUTHORIZED, "Login failed.", 401)

        val outcome = manager.syncPlaylist("p1")

        assertTrue(outcome is MStreamSyncOutcome.Failed)
        assertTrue(remote.saved.isEmpty())
        assertEquals("Road", playlists["p1"]!!.mstreamPlaylistName)
    }

    @Test
    fun syncPlaylistUploadFailureFailsWithoutSavingPlaylist() = runTest {
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))
        remote.uploadError = MStreamException(MStreamErrorKind.UPLOAD_FAILED, "disk full")

        val outcome = manager.syncPlaylist("p1")

        assertTrue(outcome is MStreamSyncOutcome.Failed)
        assertEquals("disk full", (outcome as MStreamSyncOutcome.Failed).message)
        assertTrue(remote.saved.isEmpty())
        assertNull(playlists["p1"]!!.mstreamPlaylistName)
        assertNull(songs["s1"]!!.mstreamFilepath)
    }

    @Test
    fun syncAllPlaylistsSyncsLocalOriginsSkipsMStreamAndAggregatesFailures() = runTest {
        addPlaylist("p1", name = "Spotify List")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))
        addPlaylist("p2", name = "YouTube List", origin = PlaylistOrigin.YOUTUBE)
        addSong("s2", "p2", "Two", file = localFile("two.mp3"))
        addPlaylist("p3", name = "Restored", origin = PlaylistOrigin.MSTREAM, mstreamName = "Restored")
        addSong("s3", "p3", "Three", file = localFile("three.mp3"))
        remote.failUploadNames = setOf("two.mp3")

        val result = manager.syncAllPlaylists()

        assertEquals(1, result.playlistsSynced)
        assertEquals(1, result.tracksUploaded)
        assertEquals(1, result.failures.size)
        assertTrue(result.failures.single().startsWith("YouTube List: "))
        assertEquals(listOf("one.mp3" to "/Music/Ghostify/Spotify List"), remote.uploaded)
        assertEquals(listOf("Spotify List"), remote.saved.map { it.first })
    }

    @Test
    fun syncAllPlaylistsRefusesWhenDisabledOrUnconfigured() = runTest {
        configEnabled = false
        val disabled = manager.syncAllPlaylists()
        assertEquals(0, disabled.playlistsSynced)
        assertEquals(listOf("Enable mStream sync in Settings first."), disabled.failures)

        configEnabled = true
        credentialStore.clear()
        val unconfigured = manager.syncAllPlaylists()
        assertEquals(listOf("mStream is not configured."), unconfigured.failures)
    }

    @Test
    fun syncUploadsMetadataSidecarWithTagsAndLyrics() = runTest {
        addPlaylist("p1", name = "Road")
        addSong(
            "s1",
            "p1",
            "One",
            file = localFile("one.mp3"),
            lyrics = "[00:01.00]line one",
        )

        manager.syncPlaylist("p1")

        val sidecarPath = "Music/Ghostify/Road/${MStreamPlaylistSidecar.FILE_NAME}"
        val json = remote.sidecarFiles[sidecarPath] ?: error("sidecar missing")
        val decoded = MStreamPlaylistSidecar.decode(json) ?: error("sidecar invalid")
        assertEquals("Road", decoded.playlist.name)
        assertEquals(true, decoded.playlist.lastSyncedAt != null)
        val song = decoded.songs["Music/Ghostify/Road/one.mp3"] ?: error("song missing")
        assertEquals("One", song.title)
        assertEquals("Artist", song.artists)
        assertEquals("[00:01.00]line one", song.lyrics)
    }

    @Test
    fun secondSyncTrustsMatchingManifestAndSkipsProbeAndUpload() = runTest {
        addPlaylist("p1", name = "Road")
        val one = localFile("one.mp3")!!
        addSong("s1", "p1", "One", file = one, position = 0)
        manager.syncPlaylist("p1")
        assertEquals(1, remote.uploaded.size)

        val second = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(0, second.uploadedTracks)
        assertEquals(1, remote.uploaded.size)
        assertTrue(remote.probed.isEmpty())
        val sidecarJson = remote.sidecarFiles["Music/Ghostify/Road/${MStreamPlaylistSidecar.FILE_NAME}"]!!
        val sidecarSong = MStreamPlaylistSidecar.decode(sidecarJson)!!
            .songs["Music/Ghostify/Road/one.mp3"]!!
        assertEquals(4L, sidecarSong.fileSize)
        assertNotNull(sidecarSong.sha256)
        assertTrue(sidecarSong.sha256!!.length == 64)
    }

    @Test
    fun legacyServerPathReuploadsWhenServerReportsFileMissing() = runTest {
        addPlaylist("p1", name = "Road")
        addSong(
            "s1",
            "p1",
            "One",
            file = localFile("one.mp3"),
            mstreamFilepath = "Music/Ghostify/Road/one.mp3",
        )
        remote.probeHandler = { MStreamRemoteFile(exists = false) }

        val missing = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(1, missing.uploadedTracks)
        assertEquals(1, remote.uploaded.size)
        assertEquals(listOf("Music/Ghostify/Road/one.mp3"), remote.probed)
    }

    @Test
    fun legacyServerPathReuploadsWhenServerReportsDifferentSize() = runTest {
        addPlaylist("p1", name = "Road")
        addSong(
            "s1",
            "p1",
            "One",
            file = localFile("one.mp3"),
            mstreamFilepath = "Music/Ghostify/Road/one.mp3",
        )
        remote.probeHandler = { MStreamRemoteFile(exists = true, size = 999L) }

        val wrongSize = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(1, wrongSize.uploadedTracks)
        assertEquals(1, remote.uploaded.size)
        assertEquals(listOf("Music/Ghostify/Road/one.mp3"), remote.probed)
    }

    @Test
    fun syncReuploadsWhenLocalFileChangesEvenWithSameSize() = runTest {
        addPlaylist("p1", name = "Road")
        val one = localFile("one.mp3")!!
        addSong("s1", "p1", "One", file = one)
        manager.syncPlaylist("p1")
        assertEquals(1, remote.uploaded.size)

        val oldModified = one.lastModified()
        one.writeBytes(byteArrayOf(9, 8, 7, 6))
        one.setLastModified(oldModified + 2_000L)
        remote.probeHandler = { path -> MStreamRemoteFile(exists = true, size = 4L) }
        val outcome = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(1, outcome.uploadedTracks)
        assertEquals(2, remote.uploaded.size)
    }

    @Test
    fun syncNormalizesLeadingSlashServerPathWithoutReuploading() = runTest {
        addPlaylist("p1", name = "Road")
        addSong(
            "s1",
            "p1",
            "One",
            file = localFile("one.mp3"),
            mstreamFilepath = "/Music/Ghostify/Road/one.mp3",
        )

        val outcome = manager.syncPlaylist("p1") as MStreamSyncOutcome.Success

        assertEquals(0, outcome.uploadedTracks)
        assertTrue(remote.uploaded.isEmpty())
        assertEquals(
            listOf("Road" to listOf("Music/Ghostify/Road/one.mp3")),
            remote.saved,
        )
        assertEquals("Music/Ghostify/Road/one.mp3", songs["s1"]!!.mstreamFilepath)
    }

    // ── persisted pending sync queue ─────────────────────────────────

    @Test
    fun failedPlaylistSyncStaysQueuedAndResumesOnNextRun() = runTest {
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))
        remote.failUploadNames = setOf("one.mp3")

        val failed = manager.syncPlaylist("p1")
        assertTrue(failed is MStreamSyncOutcome.Failed)
        assertEquals(setOf("p1"), pendingSyncIds)

        remote.failUploadNames = emptySet()
        val resumed = manager.resumePendingSync()
        assertEquals(1, resumed.playlistsSynced)
        assertEquals(1, resumed.tracksUploaded)
        assertTrue(pendingSyncIds.isEmpty())
    }

    @Test
    fun successfulPlaylistSyncClearsItsPendingEntry() = runTest {
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))

        val outcome = manager.syncPlaylist("p1")

        assertTrue(outcome is MStreamSyncOutcome.Success)
        assertTrue(pendingSyncIds.isEmpty())
    }

    @Test
    fun resumePendingSyncOnlyProcessesQueuedPlaylists() = runTest {
        addPlaylist("p1", name = "Queued")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))
        addPlaylist("p2", name = "Idle")
        addSong("s2", "p2", "Two", file = localFile("two.mp3"))
        pendingSyncIds += "p1"

        val result = manager.resumePendingSync()

        assertEquals(1, result.playlistsSynced)
        assertEquals(listOf("one.mp3"), remote.uploaded.map { it.first })
        assertTrue(pendingSyncIds.isEmpty())
        assertEquals(listOf("Queued"), remote.saved.map { it.first })
    }

    @Test
    fun downloadFinishedSyncIsNoOpUnlessPlaylistWasQueued() = runTest {
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))

        assertNull(manager.syncPendingPlaylist("p1"))
        assertTrue(remote.saved.isEmpty())

        manager.enqueuePlaylistSync("p1")
        val outcome = manager.syncPendingPlaylist("p1")
        assertTrue(outcome is MStreamSyncOutcome.Success)
        assertTrue(pendingSyncIds.isEmpty())
        assertEquals(1, remote.saved.size)
    }

    @Test
    fun resumePendingSyncDefersPlaylistWithActiveDownload() = runTest {
        addPlaylist("p1", name = "Road")
        addSong("s1", "p1", "One", file = localFile("one.mp3"), status = SongStatus.QUEUED)
        pendingSyncIds += "p1"

        val result = manager.resumePendingSync()

        assertEquals(0, result.playlistsSynced)
        assertTrue(remote.saved.isEmpty())
        assertEquals(setOf("p1"), pendingSyncIds)
    }

    @Test
    fun syncAllPlaylistsPersistsQueueBeforeNetworkSoInterruptedRunResumes() = runTest {
        addPlaylist("p1", name = "Spotify List")
        addSong("s1", "p1", "One", file = localFile("one.mp3"))
        addPlaylist("p2", name = "Restored", origin = PlaylistOrigin.MSTREAM, mstreamName = "Restored")
        addSong("s2", "p2", "Two", file = localFile("two.mp3"))
        remote.failUploadNames = setOf("one.mp3")

        val result = manager.syncAllPlaylists()
        assertEquals(1, result.failures.size)
        assertEquals(setOf("p1"), pendingSyncIds)

        remote.failUploadNames = emptySet()
        val resumed = manager.resumePendingSync()
        assertEquals(1, resumed.playlistsSynced)
        assertTrue(pendingSyncIds.isEmpty())
        assertEquals(listOf("Spotify List"), remote.saved.map { it.first })
    }

    // ── deletePlaylist ───────────────────────────────────────────────

    @Test
    fun deletePlaylistRemovesLinkedServerPlaylist() = runTest {
        val outcome = manager.deletePlaylist("Road")

        assertTrue(outcome is MStreamSyncOutcome.Success)
        assertEquals("Road", (outcome as MStreamSyncOutcome.Success).serverPlaylistName)
        assertEquals(listOf("Road"), remote.deleted)
    }

    @Test
    fun deletePlaylistIsDisabledWhenSyncIsOffOrUnconfigured() = runTest {
        configEnabled = false
        assertEquals(MStreamSyncOutcome.Disabled, manager.deletePlaylist("Road"))
        assertTrue(remote.deleted.isEmpty())

        configEnabled = true
        credentialStore.clear()
        assertEquals(MStreamSyncOutcome.Disabled, manager.deletePlaylist("Road"))
        assertTrue(remote.deleted.isEmpty())
    }

    @Test
    fun deletePlaylistReportsServerFailure() = runTest {
        remote.deleteError = MStreamException(MStreamErrorKind.NOT_FOUND, "playlist not found", 404)

        val outcome = manager.deletePlaylist("Road")

        assertTrue(outcome is MStreamSyncOutcome.Failed)
        assertEquals("playlist not found", (outcome as MStreamSyncOutcome.Failed).message)
    }

    // ── listPlaylists ─────────────────────────────────────────────────

    @Test
    fun listPlaylistsMarksLinkedAndRestoredPlaylistsAlreadyInLibrary() = runTest {
        addPlaylist("p1", name = "Spotify", mstreamName = "SpotifyLinked")
        addPlaylist(
            "p2",
            name = "Restored",
            origin = PlaylistOrigin.MSTREAM,
            mstreamName = "Restored",
            spotifyId = "Restored",
        )
        remote.serverPlaylists += listOf("SpotifyLinked", "Restored", "New")

        val result = manager.listPlaylists()

        assertEquals(
            listOf(
                MStreamServerPlaylistInfo("SpotifyLinked", alreadyInLibrary = true),
                MStreamServerPlaylistInfo("Restored", alreadyInLibrary = true),
                MStreamServerPlaylistInfo("New", alreadyInLibrary = false),
            ),
            result,
        )
    }

    // ── restorePlaylist ───────────────────────────────────────────────

    @Test
    fun restoreCreatesMStreamPlaylistDownloadsAudioAndDeduplicatesEntries() = runTest {
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/a.mp3",
                title = "Song A",
                artists = "Artist A",
                album = "Album A",
                durationMs = 1000,
                bitrate = 320,
            ),
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/a.mp3",
                title = "Duplicate",
                artists = "Artist A",
            ),
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/b.mp3",
                title = "Song B",
                artists = "Artist B",
            ),
            MStreamPlaylistEntry(filepath = "   ", title = "No Path", artists = "Nobody"),
        )

        val result = manager.restorePlaylist("Road")

        assertEquals("id-0", result.playlistId)
        assertEquals("Road", result.playlistName)
        assertFalse(result.alreadyInLibrary)
        assertTrue(result.wasCreated)
        assertEquals(2, result.totalTracks)
        assertEquals(2, result.downloadedTracks)
        assertEquals(0, result.failedTracks)

        val playlist = playlists["id-0"]!!
        assertEquals("Road", playlist.spotifyId)
        assertEquals("Road", playlist.name)
        assertEquals("mStream", playlist.owner)
        assertEquals(2, playlist.trackCount)
        assertEquals(PlaylistStatus.NEW, playlist.status)
        assertEquals(PlaylistOrigin.MSTREAM, playlist.origin)
        assertEquals("Road", playlist.mstreamPlaylistName)

        val restored = songsOf("id-0")
        assertEquals(listOf("Song A", "Song B"), restored.map { it.title })
        assertEquals(listOf(0, 1), restored.map { it.position })
        assertEquals(
            listOf("Music/Ghostify/a.mp3", "Music/Ghostify/b.mp3"),
            restored.map { it.mstreamFilepath },
        )
        restored.forEach { song ->
            assertEquals(SongStatus.DOWNLOADED, song.status)
            assertEquals(1234L, song.downloadedAt)
            assertNull(song.error)
            val file = File(song.filePath!!)
            assertTrue(file.isFile)
            assertTrue(file.length() > 0)
            assertEquals(file.length(), song.fileSize)
            assertEquals(musicStore.resolveOutputPath(song.artists, song.title), file)
        }
        assertEquals(
            listOf("Music/Ghostify/a.mp3", "Music/Ghostify/b.mp3"),
            remote.downloaded.map { it.first },
        )
    }

    @Test
    fun restoringAgainIsIdempotentAndDownloadsNothingWhenFilesExist() = runTest {
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/a.mp3",
                title = "Song A",
                artists = "Artist A",
            ),
        )
        manager.restorePlaylist("Road")

        val second = manager.restorePlaylist("Road")

        assertTrue(second.alreadyInLibrary)
        assertFalse(second.wasCreated)
        assertEquals(1, second.totalTracks)
        assertEquals(0, second.downloadedTracks)
        assertEquals(0, second.failedTracks)
        assertEquals(1, playlists.size)
        assertEquals(1, songs.size)
        assertEquals(1, remote.downloaded.size)
    }

    @Test
    fun restoreRetriesFailedAndMissingLocalAudioWithoutDuplicatingRows() = runTest {
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/a.mp3",
                title = "Song A",
                artists = "Artist A",
            ),
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/b.mp3",
                title = "Song B",
                artists = "Artist B",
            ),
        )
        remote.failDownloadPaths = setOf("Music/Ghostify/b.mp3")

        val first = manager.restorePlaylist("Road")

        assertFalse(first.alreadyInLibrary)
        assertEquals(2, first.totalTracks)
        assertEquals(1, first.downloadedTracks)
        assertEquals(1, first.failedTracks)
        val failed = songs.values.first { it.mstreamFilepath == "Music/Ghostify/b.mp3" }
        assertEquals(SongStatus.FAILED, failed.status)
        assertEquals("offline", failed.error)
        val downloaded = songs.values.first { it.mstreamFilepath == "Music/Ghostify/a.mp3" }
        assertEquals(SongStatus.DOWNLOADED, downloaded.status)
        File(downloaded.filePath!!).delete()

        remote.failDownloadPaths = emptySet()
        val second = manager.restorePlaylist("Road")

        assertTrue(second.alreadyInLibrary)
        assertEquals(2, second.totalTracks)
        assertEquals(2, second.downloadedTracks)
        assertEquals(0, second.failedTracks)
        assertEquals(1, playlists.size)
        assertEquals(2, songs.size)
        assertTrue(songs.values.all { it.status == SongStatus.DOWNLOADED })
        assertTrue(songs.values.all { File(it.filePath!!).isFile })
        assertEquals(3, remote.downloaded.size)
    }

    @Test
    fun restoreOnLinkedPlaylistAddsOnlyNewTracksAndDownloadsMissingAudio() = runTest {
        val existing = addPlaylist("p1", name = "Spotify List", mstreamName = "Road")
        addSong(
            "s1",
            "p1",
            "Song A",
            file = localFile("existing.mp3"),
            position = 0,
            mstreamFilepath = "Music/Ghostify/a.mp3",
        )
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/a.mp3",
                title = "Song A",
                artists = "Artist A",
            ),
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/b.mp3",
                title = "Song B",
                artists = "Artist B",
            ),
        )

        val result = manager.restorePlaylist("Road")

        assertTrue(result.alreadyInLibrary)
        assertEquals("p1", result.playlistId)
        assertEquals(2, result.totalTracks)
        assertEquals(1, result.downloadedTracks)
        assertEquals(0, result.failedTracks)
        assertEquals(2, songsOf("p1").size)
        assertEquals("Spotify List", playlists["p1"]!!.name)
        assertEquals(PlaylistOrigin.SPOTIFY, playlists["p1"]!!.origin)
        assertEquals(existing.mstreamPlaylistName, playlists["p1"]!!.mstreamPlaylistName)
        assertEquals(listOf("Music/Ghostify/b.mp3"), remote.downloaded.map { it.first })
    }

    @Test
    fun restoreAppliesSidecarMetadataWhenPresent() = runTest {
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/a.mp3",
                title = "Server title",
                artists = "Server artist",
            ),
        )
        remote.sidecarFiles["Music/Ghostify/Road/${MStreamPlaylistSidecar.FILE_NAME}"] =
            """{"schema":1,"playlist":{"name":"Road","owner":"Owner","coverUrl":"https://cover","sortOrder":3,"sortField":"title","sortDescending":true,"createdAt":123,"lastSyncedAt":456},"songs":[{"filepath":"Music/Ghostify/Road/a.mp3","spotifyId":"yt-1","title":"Edited title","artists":"Edited artist","album":"Edited album","durationMs":1000,"coverUrl":"https://track-cover","lyrics":"la la","lyricsSource":"user","lyricsEdited":true,"metadataEdited":true,"ytId":"yt-1","ytUrl":"https://youtube/1","ytName":"YT name","ytChannel":"YT channel","bitrate":320,"addedAt":789}]}"""

        val result = manager.restorePlaylist("Road")

        assertEquals("id-0", result.playlistId)
        val playlist = playlists["id-0"]!!
        assertEquals("Owner", playlist.owner)
        assertEquals("https://cover", playlist.coverUrl)
        assertEquals(3, playlist.sortOrder)
        assertEquals("title", playlist.sortField)
        assertEquals(true, playlist.sortDescending)
        assertEquals(123L, playlist.createdAt)
        assertEquals(456L, playlist.lastSyncedAt)
        val song = songsOf("id-0").single()
        assertEquals("Edited title", song.title)
        assertEquals("Edited artist", song.artists)
        assertEquals("Edited album", song.album)
        assertEquals("https://track-cover", song.coverUrl)
        assertEquals("la la", song.lyrics)
        assertEquals("user", song.lyricsSource)
        assertEquals(true, song.lyricsEdited)
        assertEquals(true, song.metadataEdited)
        assertEquals("yt-1", song.ytId)
        assertEquals("https://youtube/1", song.ytUrl)
        assertEquals("YT name", song.ytName)
        assertEquals("YT channel", song.ytChannel)
        assertEquals(320, song.bitrate)
        assertEquals(789L, song.addedAt)
    }

    @Test
    fun restoreUsesOriginalOriginAndSourceFromSidecar() = runTest {
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/a.mp3",
                title = "Server title",
                artists = "Server artist",
            ),
        )
        remote.sidecarFiles["Music/Ghostify/Road/${MStreamPlaylistSidecar.FILE_NAME}"] =
            """{"schema":2,"playlist":{"name":"Road","owner":"Owner","origin":"YOUTUBE","sourceId":"https://youtube.com/playlist?list=abc","coverUrl":"https://cover","sortField":"title"},"songs":[]}"""

        manager.restorePlaylist("Road")

        val playlist = playlists["id-0"]!!
        assertEquals(PlaylistOrigin.YOUTUBE, playlist.origin)
        assertEquals("https://youtube.com/playlist?list=abc", playlist.spotifyId)
        assertEquals("Road", playlist.mstreamPlaylistName)
        assertEquals("Owner", playlist.owner)
    }

    @Test
    fun prepareRestoreCreatesRowsWithoutDownloadingAudio() = runTest {
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/a.mp3",
                title = "A",
                artists = "Artist A",
            ),
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/b.mp3",
                title = "B",
                artists = "Artist B",
            ),
        )

        val result = manager.prepareRestorePlaylist("Road")

        assertEquals(2, result.totalTracks)
        assertEquals(0, result.downloadedTracks)
        assertEquals(0, result.failedTracks)
        assertTrue(remote.downloaded.isEmpty())
        assertEquals(
            listOf(SongStatus.PENDING, SongStatus.PENDING),
            songsOf("id-0").map { it.status },
        )
    }

    @Test
    fun restoreMergesSameOriginalPlaylistWhenSidecarMatches() = runTest {
        addPlaylist(
            "p1",
            name = "Road",
            origin = PlaylistOrigin.YOUTUBE,
            spotifyId = "https://youtube.com/playlist?list=abc",
            owner = "Owner",
        )
        addSong(
            "s1",
            "p1",
            "A",
            file = localFile("a.mp3"),
            position = 0,
            mstreamFilepath = "Music/Ghostify/Road/a.mp3",
        )
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/a.mp3",
                title = "A",
                artists = "Artist A",
            ),
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/b.mp3",
                title = "B",
                artists = "Artist B",
            ),
        )
        remote.sidecarFiles["Music/Ghostify/Road/${MStreamPlaylistSidecar.FILE_NAME}"] =
            """{"schema":2,"playlist":{"name":"Road","owner":"Owner","origin":"YOUTUBE","sourceId":"https://youtube.com/playlist?list=abc"},"songs":[]}"""

        val result = manager.restorePlaylist("Road")

        assertTrue(result.alreadyInLibrary)
        assertEquals("p1", result.playlistId)
        assertEquals(1, result.downloadedTracks)
        assertEquals("p1", result.playlistId)
        assertEquals(2, songsOf("p1").size)
        assertEquals(PlaylistOrigin.YOUTUBE, playlists["p1"]!!.origin)
        assertEquals("Road", playlists["p1"]!!.mstreamPlaylistName)
        assertEquals(listOf("Music/Ghostify/Road/b.mp3"), remote.downloaded.map { it.first })
    }

    @Test
    fun restoreDoesNotMergeSameNameWhenOriginalDetailsDiffer() = runTest {
        addPlaylist(
            "p1",
            name = "Road",
            origin = PlaylistOrigin.SPOTIFY,
            spotifyId = "spotify-id",
            owner = "Someone else",
        )
        addSong(
            "s1",
            "p1",
            "Local",
            file = localFile("local.mp3"),
            mstreamFilepath = "Music/Ghostify/Road/local.mp3",
        )
        remote.loaded["Road"] = listOf(
            MStreamPlaylistEntry(
                filepath = "Music/Ghostify/Road/a.mp3",
                title = "A",
                artists = "Artist A",
            ),
        )
        remote.sidecarFiles["Music/Ghostify/Road/${MStreamPlaylistSidecar.FILE_NAME}"] =
            """{"schema":2,"playlist":{"name":"Road","owner":"Owner","origin":"YOUTUBE","sourceId":"https://youtube.com/playlist?list=abc"},"songs":[]}"""

        val result = manager.restorePlaylist("Road")

        assertFalse(result.alreadyInLibrary)
        assertEquals(2, playlists.size)
        assertEquals(PlaylistOrigin.YOUTUBE, playlists["id-0"]!!.origin)
        assertEquals(1, songsOf("p1").size)
    }

    @Test
    fun restoreThrowsNotConfiguredWhenSettingsMissing() = runTest {
        credentialStore.clear()

        val error = expectMStreamError { manager.restorePlaylist("Road") }

        assertEquals(MStreamErrorKind.NOT_CONFIGURED, error.kind)
    }

    // ── helpers ───────────────────────────────────────────────────────

    private suspend fun expectMStreamError(block: suspend () -> Unit): MStreamException {
        try {
            block()
        } catch (e: MStreamException) {
            return e
        }
        throw AssertionError("Expected an MStreamException")
    }

    private class FakeRemote : MStreamRemote {
        var authResult = MStreamSession(vpaths = listOf("Music"))
        var authenticateCalls = 0
        var uploadsAllowedResult = true
        var uploadsAllowedCalls = 0
        var deleteError: MStreamException? = null
        var uploadError: MStreamException? = null
        var failUploadNames: Set<String> = emptySet()
        var renameError: MStreamException? = null
        var saveError: MStreamException? = null
        var failDownloadPaths: Set<String> = emptySet()

        val uploaded = ArrayList<Pair<String, String>>()
        val saved = ArrayList<Pair<String, List<String>>>()
        val renamed = ArrayList<Pair<String, String>>()
        val deleted = ArrayList<String>()
        val downloaded = ArrayList<Pair<String, File>>()
        val sidecars = ArrayList<Pair<String, String>>()
        val sidecarFiles = HashMap<String, String>()
        val loaded = HashMap<String, List<MStreamPlaylistEntry>>()
        val serverPlaylists = ArrayList<String>()
        val probed = ArrayList<String>()
        var probeHandler: (String) -> MStreamRemoteFile? = { null }

        override suspend fun authenticate(): MStreamSession {
            authenticateCalls++
            return authResult
        }

        override suspend fun uploadsAllowed(): Boolean {
            uploadsAllowedCalls++
            return uploadsAllowedResult
        }

        override suspend fun listPlaylists(): List<String> = serverPlaylists.toList()

        override suspend fun loadPlaylist(name: String): List<MStreamPlaylistEntry> =
            loaded[name] ?: emptyList()

        override suspend fun savePlaylist(title: String, songs: List<String>) {
            saveError?.let { throw it }
            saved += title to songs
        }

        override suspend fun renamePlaylist(oldName: String, newName: String) {
            renamed += oldName to newName
            renameError?.let { throw it }
        }

        override suspend fun deletePlaylist(name: String) {
            deleteError?.let { throw it }
            deleted += name
        }

        override suspend fun uploadAudio(file: File, virtualDirectory: String) {
            uploadError?.let { throw it }
            if (file.name in failUploadNames) {
                throw MStreamException(MStreamErrorKind.UPLOAD_FAILED, "rejected " + file.name)
            }
            if (file.name == MStreamPlaylistSidecar.FILE_NAME) {
                sidecars += file.name to virtualDirectory
                sidecarFiles[virtualDirectory.trimStart('/') + "/" + file.name] = file.readText()
                return
            }
            uploaded += file.name to virtualDirectory
        }

        override suspend fun probeAudio(filepath: String): MStreamRemoteFile? {
            probed += filepath
            return probeHandler(filepath)
        }

        override suspend fun downloadAudio(filepath: String, destination: File) {
            if (filepath.endsWith("/" + MStreamPlaylistSidecar.FILE_NAME)) {
                val content = sidecarFiles[filepath]
                    ?: throw MStreamException(MStreamErrorKind.NOT_FOUND, "no sidecar", 404)
                destination.parentFile?.mkdirs()
                destination.writeText(content)
                return
            }
            if (filepath in failDownloadPaths) {
                throw MStreamException(MStreamErrorKind.DOWNLOAD_FAILED, "offline")
            }
            destination.parentFile?.mkdirs()
            destination.writeBytes(("audio:" + filepath).toByteArray())
            downloaded += filepath to destination
        }
    }
}
