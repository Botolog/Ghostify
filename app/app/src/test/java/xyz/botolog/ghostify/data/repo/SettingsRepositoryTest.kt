package xyz.botolog.ghostify.data.repo

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import xyz.botolog.ghostify.data.db.dao.SettingDao
import xyz.botolog.ghostify.data.db.entity.SettingEntity

class SettingsRepositoryTest {

    private lateinit var settingDao: SettingDao
    private lateinit var repository: SettingsRepository

    @Before
    fun setup() {
        settingDao = mockk()
        repository = SettingsRepository(settingDao)
    }

    @Test
    fun observeLoopPlaylists_defaultsToTrueWhenMissing() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_LOOP_PLAYLISTS)
        } returns flowOf(null)

        assertTrue(repository.observeLoopPlaylists().first())
    }

    @Test
    fun observeLoopPlaylists_readsStoredValue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_LOOP_PLAYLISTS)
        } returns flowOf("false")

        assertFalse(repository.observeLoopPlaylists().first())
    }

    @Test
    fun setLoopPlaylists_persistsBooleanValue() = runTest {
        val setting = SettingEntity(SettingsRepository.KEY_LOOP_PLAYLISTS, "false")
        coEvery { settingDao.upsert(setting) } returns Unit

        repository.setLoopPlaylists(false)

        coVerify(exactly = 1) { settingDao.upsert(setting) }
    }

    @Test
    fun defaultFullPlayerLayoutIsNormal() {
        assertEquals("normal", SettingsRepository.DEFAULT_FULL_PLAYER_LAYOUT)
    }

    @Test
    fun observeFullPlayerLayout_defaultsToNormalWhenMissing() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_FULL_PLAYER_LAYOUT)
        } returns flowOf(null)

        assertEquals("normal", repository.observeFullPlayerLayout().first())
    }

    @Test
    fun observeFullPlayerLayout_readsStoredValue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_FULL_PLAYER_LAYOUT)
        } returns flowOf("super_compact")

        assertEquals("super_compact", repository.observeFullPlayerLayout().first())
    }

    @Test
    fun observeFullPlayerLayout_readsLegacyBooleanValue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_FULL_PLAYER_LAYOUT)
        } returns flowOf("true")

        assertEquals("true", repository.observeFullPlayerLayout().first())
    }

    @Test
    fun getFullPlayerLayout_returnsDefaultWhenMissing() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_FULL_PLAYER_LAYOUT) } returns null

        assertEquals("normal", repository.getFullPlayerLayout())
    }

    @Test
    fun getFullPlayerLayout_readsStoredValue() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_FULL_PLAYER_LAYOUT) } returns "compact"

        assertEquals("compact", repository.getFullPlayerLayout())
    }

    @Test
    fun setFullPlayerLayout_roundTripsStoredValue() = runTest {
        val stored = mutableMapOf<String, String?>()
        coEvery { settingDao.upsert(any()) } answers {
            stored[firstArg<SettingEntity>().key] = firstArg<SettingEntity>().value
        }
        coEvery { settingDao.getValue(any()) } answers { stored[firstArg()] }

        repository.setFullPlayerLayout("super_compact")
        assertEquals("super_compact", repository.getFullPlayerLayout())

        repository.setFullPlayerLayout("normal")
        assertEquals("normal", repository.getFullPlayerLayout())
    }

    @Test
    fun setFullPlayerLayout_persistsUnderLegacyKey() = runTest {
        val stored = mutableMapOf<String, String?>()
        coEvery { settingDao.upsert(any()) } answers {
            stored[firstArg<SettingEntity>().key] = firstArg<SettingEntity>().value
        }

        repository.setFullPlayerLayout("compact")

        assertEquals("compact", stored[SettingsRepository.KEY_FULL_PLAYER_LAYOUT])
        assertEquals("full_player_compact", SettingsRepository.KEY_FULL_PLAYER_LAYOUT)
    }

    @Test
    fun defaultShowQueueCoversIsTrue() {
        assertTrue(SettingsRepository.DEFAULT_SHOW_QUEUE_COVERS)
    }

    @Test
    fun observeShowQueueCovers_defaultsToTrueWhenMissing() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_SHOW_QUEUE_COVERS)
        } returns flowOf(null)

        assertTrue(repository.observeShowQueueCovers().first())
    }

    @Test
    fun observeShowQueueCovers_keepsExplicitlyStoredFalse() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_SHOW_QUEUE_COVERS)
        } returns flowOf("false")

        assertFalse(repository.observeShowQueueCovers().first())
    }

    @Test
    fun observeShowQueueCovers_readsStoredTrue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_SHOW_QUEUE_COVERS)
        } returns flowOf("true")

        assertTrue(repository.observeShowQueueCovers().first())
    }

    @Test
    fun getShowQueueCovers_returnsTrueWhenMissing() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_SHOW_QUEUE_COVERS) } returns null

        assertTrue(repository.getShowQueueCovers())
    }

    @Test
    fun defaultIncludePreReleaseUpdatesIsFalse() {
        assertFalse(SettingsRepository.DEFAULT_INCLUDE_PRE_RELEASE_UPDATES)
    }

    @Test
    fun observeIncludePreReleaseUpdates_defaultsToFalseWhenMissing() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_INCLUDE_PRE_RELEASE_UPDATES)
        } returns flowOf(null)

        assertFalse(repository.observeIncludePreReleaseUpdates().first())
    }

    @Test
    fun observeIncludePreReleaseUpdates_readsStoredTrue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_INCLUDE_PRE_RELEASE_UPDATES)
        } returns flowOf("true")

        assertTrue(repository.observeIncludePreReleaseUpdates().first())
    }

    @Test
    fun setIncludePreReleaseUpdates_persistsBooleanValue() = runTest {
        val setting = SettingEntity(SettingsRepository.KEY_INCLUDE_PRE_RELEASE_UPDATES, "true")
        coEvery { settingDao.upsert(setting) } returns Unit

        repository.setIncludePreReleaseUpdates(true)

        coVerify(exactly = 1) { settingDao.upsert(setting) }
    }

    @Test
    fun getShowQueueCovers_keepsExplicitlyStoredFalse() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_SHOW_QUEUE_COVERS) } returns "false"

        assertFalse(repository.getShowQueueCovers())
    }

    @Test
    fun setShowQueueCovers_persistsBooleanValue() = runTest {
        val setting = SettingEntity(SettingsRepository.KEY_SHOW_QUEUE_COVERS, "false")
        coEvery { settingDao.upsert(setting) } returns Unit

        repository.setShowQueueCovers(false)

        coVerify(exactly = 1) { settingDao.upsert(setting) }
    }

    @Test
    fun defaultHideFailedSongsIsFalse() {
        assertFalse(SettingsRepository.DEFAULT_HIDE_FAILED_SONGS)
    }

    @Test
    fun observeHideFailedSongs_defaultsToFalseWhenMissing() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_HIDE_FAILED_SONGS)
        } returns flowOf(null)

        assertFalse(repository.observeHideFailedSongs().first())
    }

    @Test
    fun observeHideFailedSongs_readsStoredTrue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_HIDE_FAILED_SONGS)
        } returns flowOf("true")

        assertTrue(repository.observeHideFailedSongs().first())
    }

    @Test
    fun getHideFailedSongs_returnsStoredValue() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_HIDE_FAILED_SONGS) } returns "true"
        assertTrue(repository.getHideFailedSongs())
    }

    @Test
    fun setHideFailedSongs_persistsBooleanValue() = runTest {
        val setting = SettingEntity(SettingsRepository.KEY_HIDE_FAILED_SONGS, "true")
        coEvery { settingDao.upsert(setting) } returns Unit

        repository.setHideFailedSongs(true)

        coVerify(exactly = 1) { settingDao.upsert(setting) }
    }

    // ── concurrent_downloads clamp ────────────────────────────────────

    @Test
    fun getConcurrency_clampsLegacyStoredValueAboveTheMaximum() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_CONCURRENCY) } returns "99999"

        assertEquals(SettingsRepository.MAX_CONCURRENCY, repository.getConcurrency())
        assertEquals(8, repository.getConcurrency())
    }

    @Test
    fun getConcurrency_clampsStoredValueBelowTheMinimum() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_CONCURRENCY) } returns "0"

        assertEquals(SettingsRepository.MIN_CONCURRENCY, repository.getConcurrency())
        assertEquals(1, repository.getConcurrency())
    }

    @Test
    fun getConcurrency_fallsBackToDefaultWhenMissing() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_CONCURRENCY) } returns null

        assertEquals(SettingsRepository.DEFAULT_CONCURRENCY, repository.getConcurrency())
    }

    @Test
    fun observeConcurrency_clampsLegacyStoredValueAboveTheMaximum() = runTest {
        every { settingDao.observeValue(SettingsRepository.KEY_CONCURRENCY) } returns flowOf("500")

        assertEquals(8, repository.observeConcurrency().first())
    }

    @Test
    fun observeConcurrency_clampsStoredValueBelowTheMinimum() = runTest {
        every { settingDao.observeValue(SettingsRepository.KEY_CONCURRENCY) } returns flowOf("-3")

        assertEquals(1, repository.observeConcurrency().first())
    }

    @Test
    fun setConcurrency_clampsValueBeforePersisting() = runTest {
        val clamped = SettingEntity(SettingsRepository.KEY_CONCURRENCY, "8")
        coEvery { settingDao.upsert(clamped) } returns Unit

        repository.setConcurrency(1000)

        coVerify(exactly = 1) { settingDao.upsert(clamped) }
    }

    // ── mStream server sync ───────────────────────────────────────────

    @Test
    fun mStreamSettingKeysAreStable() {
        assertEquals("mstream_server_url", SettingsRepository.KEY_MSTREAM_URL)
        assertEquals("mstream_username", SettingsRepository.KEY_MSTREAM_USERNAME)
        assertEquals("mstream_sync_enabled", SettingsRepository.KEY_MSTREAM_ENABLED)
        assertEquals("mstream_library", SettingsRepository.KEY_MSTREAM_LIBRARY)
    }

    @Test
    fun observeMStreamUrl_defaultsToBlankWhenMissing() = runTest {
        every { settingDao.observeValue(SettingsRepository.KEY_MSTREAM_URL) } returns flowOf(null)

        assertEquals("", repository.observeMStreamUrl().first())
    }

    @Test
    fun observeMStreamUrl_readsStoredValue() = runTest {
        every {
            settingDao.observeValue(SettingsRepository.KEY_MSTREAM_URL)
        } returns flowOf("https://music.example.com")

        assertEquals("https://music.example.com", repository.observeMStreamUrl().first())
    }

    @Test
    fun setMStreamUrl_trimsAndPersists() = runTest {
        val expected = SettingEntity(SettingsRepository.KEY_MSTREAM_URL, "https://music.example.com")
        coEvery { settingDao.upsert(expected) } returns Unit

        repository.setMStreamUrl("  https://music.example.com  ")

        coVerify(exactly = 1) { settingDao.upsert(expected) }
    }

    @Test
    fun getMStreamUrl_returnsStoredOrBlank() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_URL) } returns null
        assertEquals("", repository.getMStreamUrl())

        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_URL) } returns "https://m.example.com"
        assertEquals("https://m.example.com", repository.getMStreamUrl())
    }

    @Test
    fun observeMStreamUsername_readsStoredValue() = runTest {
        every { settingDao.observeValue(SettingsRepository.KEY_MSTREAM_USERNAME) } returns flowOf("alice")

        assertEquals("alice", repository.observeMStreamUsername().first())
    }

    @Test
    fun setMStreamUsername_trimsAndPersists() = runTest {
        val expected = SettingEntity(SettingsRepository.KEY_MSTREAM_USERNAME, "alice")
        coEvery { settingDao.upsert(expected) } returns Unit

        repository.setMStreamUsername("  alice  ")

        coVerify(exactly = 1) { settingDao.upsert(expected) }
    }

    @Test
    fun getMStreamUsername_returnsStoredOrBlank() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_USERNAME) } returns null
        assertEquals("", repository.getMStreamUsername())

        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_USERNAME) } returns "alice"
        assertEquals("alice", repository.getMStreamUsername())
    }

    @Test
    fun observeMStreamEnabled_defaultsToFalseAndReadsStoredTrue() = runTest {
        every { settingDao.observeValue(SettingsRepository.KEY_MSTREAM_ENABLED) } returns flowOf(null)
        assertFalse(repository.observeMStreamEnabled().first())

        every { settingDao.observeValue(SettingsRepository.KEY_MSTREAM_ENABLED) } returns flowOf("true")
        assertTrue(repository.observeMStreamEnabled().first())

        every { settingDao.observeValue(SettingsRepository.KEY_MSTREAM_ENABLED) } returns flowOf("garbage")
        assertFalse(repository.observeMStreamEnabled().first())
    }

    @Test
    fun getMStreamEnabled_readsStoredValue() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_ENABLED) } returns null
        assertFalse(repository.getMStreamEnabled())

        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_ENABLED) } returns "true"
        assertTrue(repository.getMStreamEnabled())
    }

    @Test
    fun setMStreamEnabled_persistsBooleanString() = runTest {
        val expected = SettingEntity(SettingsRepository.KEY_MSTREAM_ENABLED, "true")
        coEvery { settingDao.upsert(expected) } returns Unit

        repository.setMStreamEnabled(true)

        coVerify(exactly = 1) { settingDao.upsert(expected) }
    }

    @Test
    fun observeMStreamLibrary_readsStoredValue() = runTest {
        every { settingDao.observeValue(SettingsRepository.KEY_MSTREAM_LIBRARY) } returns flowOf("Music")

        assertEquals("Music", repository.observeMStreamLibrary().first())
    }

    @Test
    fun setMStreamLibrary_trimsAndPersists() = runTest {
        val expected = SettingEntity(SettingsRepository.KEY_MSTREAM_LIBRARY, "Music")
        coEvery { settingDao.upsert(expected) } returns Unit

        repository.setMStreamLibrary("  Music  ")

        coVerify(exactly = 1) { settingDao.upsert(expected) }
    }

    @Test
    fun getMStreamLibrary_returnsStoredOrBlank() = runTest {
        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_LIBRARY) } returns null
        assertEquals("", repository.getMStreamLibrary())

        coEvery { settingDao.getValue(SettingsRepository.KEY_MSTREAM_LIBRARY) } returns "Music"
        assertEquals("Music", repository.getMStreamLibrary())
    }
    @Test
    fun pendingMStreamSyncPlaylistIds_roundTripDeduplicatedAndTrimmed() = runTest {
        val stored = mutableMapOf<String, String?>()
        coEvery { settingDao.upsert(any()) } answers {
            val entity = firstArg<SettingEntity>()
            stored[entity.key] = entity.value
        }
        coEvery { settingDao.getValue(any()) } answers { stored[firstArg()] }

        repository.setMStreamPendingSyncPlaylistIds(listOf(" p2 ", "p1", "p2", ""))

        assertEquals(listOf("p2", "p1"), repository.getMStreamPendingSyncPlaylistIds())
        assertEquals("p2\np1", stored[SettingsRepository.KEY_MSTREAM_PENDING_SYNC])

        repository.setMStreamPendingSyncPlaylistIds(emptyList())
        assertTrue(repository.getMStreamPendingSyncPlaylistIds().isEmpty())
    }

}
