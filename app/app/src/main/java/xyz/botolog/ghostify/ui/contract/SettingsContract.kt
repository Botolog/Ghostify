package xyz.botolog.ghostify.ui.contract

import xyz.botolog.ghostify.mstream.MStreamServerPlaylistInfo
import xyz.botolog.ghostify.python.PythonLibraryInfo
import xyz.botolog.ghostify.ui.model.Bitrate
import xyz.botolog.ghostify.ui.model.CacheStats
import xyz.botolog.ghostify.ui.model.FullPlayerLayout
import xyz.botolog.ghostify.update.DownloadState
import xyz.botolog.ghostify.update.UpdateInfo
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * ViewModel contract for the Settings screen.
 *
 * The contract is the single place that talks to the settings repository, so values
 * "persist and are used for new downloads / new saves" by construction: the download
 * and add-playlist flows read the same repository the contract writes.
 */
interface SettingsContract {

    /** Observable UI state for the Settings screen. */
    val state: StateFlow<SettingsUiState>

    /** One-shot event to request the UI to open the SAF directory picker. */
    val openStoragePicker: SharedFlow<Unit>

    /**
     * Update the download bitrate preference.
     *
     * @param bitrate the new bitrate to apply.
     */
    fun setBitrate(bitrate: Bitrate)

    /**
     * Triggers the SAF storage-picker flow via [openStoragePicker].
     */
    fun changeStoragePath()

    /**
     * Persists a chosen storage directory from the SAF picker.
     *
     * @param path the resolved filesystem path from the SAF picker.
     */
    fun setStoragePath(path: String)

    /**
     * Resets the storage path to the app-scoped default (getExternalFilesDir).
     */
    fun resetStoragePath()

    /**
     * Update the maximum number of concurrent downloads.
     *
     * @param count desired concurrency; clamped to a minimum of 1.
     */
    fun setConcurrency(count: Int)

    /**
     * Enable or disable auto-download when a playlist is added.
     *
     * @param enabled `true` to start downloads immediately on add.
     */
    fun setAutoDownload(enabled: Boolean)

    /**
     * Enable or disable showing album covers in the queue editor.
     *
     * @param enabled `true` to show covers in the queue.
     */
    fun setShowQueueCovers(enabled: Boolean)

    /** Visually hide failed/errored songs from playlist track lists. */
    fun setHideFailedSongs(enabled: Boolean)

    fun setLoopPlaylists(enabled: Boolean)

    /**
     * Update the full-player layout preference.
     *
     * @param layout the layout to render the full player with.
     */
    fun setFullPlayerLayout(layout: FullPlayerLayout)

    /**
     * Update the landscape controls side preference.
     *
     * @param side "left" or "right".
     */
    fun setLandscapeControlsSide(side: String)

    /**
     * Update the global UI scale (browser-zoom style).
     *
     * @param scale scale factor where 1.0f == 100%; clamped to 0.75..1.5.
     */
    fun setAppScale(scale: Float)

    /**
     * Resets the global UI scale to 100%.
     */
    fun resetAppScale()

    /**
     * Deletes orphan/cache files; library records are untouched.
     */
    fun clearCache()

    /**
     * Dismisses the migration dialog and clears the result.
     */
    fun dismissMigration()

    /**
     * Migrates all downloaded songs from the old storage path to the new one.
     */
    fun migrateSongs()

    /**
     * Enable or disable offering pre-release GitHub versions in update checks.
     *
     * @param enabled `true` to treat pre-releases (beta/RC builds) as update candidates.
     */
    fun setIncludePreReleaseUpdates(enabled: Boolean)

    /**
     * Checks for a new release on GitHub.
     */
    fun checkForUpdate()

    /**
     * Starts downloading the update APK after user confirmation.
     */
    fun confirmUpdate()

    /**
     * Resumes a paused or failed update download from preserved progress.
     */
    fun resumeUpdate()

    /**
     * Pauses an active update download while preserving partial progress.
     */
    fun pauseUpdate()

    /**
     * Cancels an active update download and discards partial progress.
     */
    fun cancelUpdate()

    /**
     * Dismisses the update dialog and clears the update info.
     */
    fun dismissUpdate()

    /**
     * Triggers installation of the downloaded update APK.
     */
    fun installUpdate()

    /** Reads the loaded Python library versions into the diagnostics sheet. */
    fun showPythonLibraries()

    /** Dismisses the diagnostics sheet. */
    fun dismissPythonLibraries()

    // ── mStream server sync ───────────────────────────────────────────

    /** Persists the mStream server base URL (must be HTTPS). */
    fun setMStreamUrl(value: String)

    /** Persists the mStream account username. */
    fun setMStreamUsername(value: String)

    /** Persists the mStream account password in the encrypted credential store. */
    fun setMStreamCredential(value: String)

    /** Enables or disables syncing local playlists to mStream. */
    fun setMStreamEnabled(enabled: Boolean)

    /** Selects which mStream library (vpath) receives uploads. */
    fun setMStreamLibrary(name: String)

    /** Tests the mStream connection and loads the available libraries. */
    fun testMStreamConnection()

    /** Validates and saves a complete mStream account, then loads its playlists. */
    fun authenticateMStream(baseUrl: String, username: String, credential: String)

    /** Forgets the saved mStream password and disables sync. */
    fun logoutMStream()

    /** Uploads local audio and pushes every eligible playlist to mStream. */
    fun syncMStreamNow()

    /** Loads server playlists for the restore list. */
    fun loadMStreamServerPlaylists()

    /** Restores a playlist from mStream and downloads missing audio. */
    fun restoreMStreamPlaylist(name: String)

    /**
     * Immutable UI state for the Settings screen.
     *
     * @property bitrate current download bitrate preference.
     * @property storagePath absolute path to the music directory.
     * @property concurrentDownloads maximum number of parallel downloads.
     * @property autoDownloadOnAdd `true` when auto-download is enabled.
     * @property cacheStats current cache statistics (orphan file count and size).
     * @property isClearingCache `true` while the clear-cache operation is running.
     * @property pendingMigrationPath if non-null, a storage change just happened and
     *   songs exist at the old path — the UI should show a migration dialog.
     * @property isMigrating `true` while a migration is in progress.
     * @property migrationResult summary after migration finishes (e.g. "12 moved, 2 failed").
     * @property fullPlayerLayout layout the full player overlay renders with.
     * @property isLoadingPythonLibraries `true` while the library report is read.
     * @property showPythonLibraries `true` while the diagnostics sheet is open.
     * @property pythonLibraries loaded library rows (name, version, source).
     * @property pythonLibrariesError human-readable error when the report failed.
     * @property pythonVersion version of the interpreter running the app's Python.
     * @property pythonImplementation interpreter implementation name.
     * @property includePreReleaseUpdates `true` when pre-release GitHub versions
     *   should be offered in update checks.
     */
    data class SettingsUiState(
        val bitrate: Bitrate = Bitrate.MEDIUM,
        val storagePath: String = "",
        val concurrentDownloads: Int = 1,
        val autoDownloadOnAdd: Boolean = false,
        val landscapeControlsSide: String = "left",
        val showQueueCovers: Boolean = true,
        val hideFailedSongs: Boolean = false,
        val loopPlaylists: Boolean = true,
        val appScale: Float = 1.0f,
        val cacheStats: CacheStats = CacheStats(0, 0),
        val isClearingCache: Boolean = false,
        val pendingMigrationPath: String? = null,
        val isMigrating: Boolean = false,
        val migrationResult: String? = null,
        val isCheckingUpdate: Boolean = false,
        val updateInfo: UpdateInfo? = null,
        val showUpdateDialog: Boolean = false,
        val downloadState: DownloadState = DownloadState.Idle,
        val updateError: String? = null,
        val fullPlayerLayout: FullPlayerLayout = FullPlayerLayout.NORMAL,
        val isLoadingPythonLibraries: Boolean = false,
        val showPythonLibraries: Boolean = false,
        val pythonLibraries: List<PythonLibraryInfo> = emptyList(),
        val pythonLibrariesError: String? = null,
        val pythonVersion: String? = null,
        val pythonImplementation: String? = null,
        val includePreReleaseUpdates: Boolean = false,
        val mstreamServerUrl: String = "",
        val mstreamUsername: String = "",
        val mstreamHasCredential: Boolean = false,
        val mstreamEnabled: Boolean = false,
        val mstreamLibraries: List<String> = emptyList(),
        val mstreamSelectedLibrary: String = "",
        val mstreamTesting: Boolean = false,
        val mstreamTestMessage: String? = null,
        val mstreamTestSuccess: Boolean = false,
        val mstreamSyncing: Boolean = false,
        val mstreamSyncMessage: String? = null,
        val mstreamServerPlaylists: List<MStreamServerPlaylistInfo> = emptyList(),
        val mstreamLoadingPlaylists: Boolean = false,
        val mstreamRestoringPlaylist: String? = null,
        val mstreamRestoreMessage: String? = null,
    )
}
