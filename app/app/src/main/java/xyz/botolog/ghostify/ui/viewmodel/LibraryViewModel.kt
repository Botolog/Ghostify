package xyz.botolog.ghostify.ui.viewmodel

import xyz.botolog.ghostify.data.db.entity.PlaylistEntity
import xyz.botolog.ghostify.data.repo.DeletePlaylistUseCase
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.download.DownloadManager
import xyz.botolog.ghostify.download.DownloadProgress
import xyz.botolog.ghostify.download.DownloadRunState
import xyz.botolog.ghostify.mstream.MStreamException
import xyz.botolog.ghostify.mstream.MStreamRefreshBus
import xyz.botolog.ghostify.mstream.MStreamSyncController
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.ui.contract.LibraryContract
import xyz.botolog.ghostify.ui.contract.LibraryContract.LibraryUiState
import xyz.botolog.ghostify.ui.model.PlaylistUi
import xyz.botolog.ghostify.ui.model.PlaylistStatus as UiPlaylistStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import timber.log.Timber

/**
 * Backs the Library screen.
 *
 * Rows come from [PlaylistRepository.observePlaylists] (newest first); the live
 * download badges (downloaded count / progress percent / status) are merged from
 * each playlist's [DownloadManager.observeProgress] stream so the library stays
 * correct before, during and after a download run.
 *
 * @property repo playlist persistence layer.
 * @property downloads download orchestration layer.
 * @property deletion full playlist deletion (rows, media files, artwork, player state).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModel(
    private val repo: PlaylistRepository,
    private val downloads: DownloadManager,
    private val deletion: DeletePlaylistUseCase,
    private val settings: SettingsRepository? = null,
    private val mstreamSync: MStreamSyncController? = null,
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ContractViewModel(), LibraryContract {

    private val _state = MutableStateFlow(LibraryUiState())
    override val state: StateFlow<LibraryUiState> = _state.asStateFlow()

    private val _restoreStarted = MutableSharedFlow<String>(extraBufferCapacity = 1)
    override val restoreStarted: SharedFlow<String> = _restoreStarted.asSharedFlow()

    init {
        Timber.i("LibraryViewModel: init")
        launch { loadServerPlaylists() }
        launch {
            MStreamRefreshBus.requests.collect { loadServerPlaylists() }
        }
        launch {
            repo.observePlaylists()
                .flatMapLatest { playlists ->
                    if (playlists.isEmpty()) {
                        flowOf(emptyList())
                    } else {
                        combine(playlists.map { downloads.observeProgress(it.id) }) { progress ->
                            playlists.mapIndexed { index, playlist ->
                                mapPlaylist(playlist, progress[index])
                            }
                        }
                    }
                }
                // Mapping every playlist row is driven by each playlist's progress
                // stream; keep it off Main so a library of downloading playlists
                // never blocks the UI thread.
                .flowOn(backgroundDispatcher)
                .catch { e ->
                    Timber.e(e, "LibraryViewModel: playlist stream FAILED")
                    _state.update { it.copy(loading = false) }
                }
                .collect { rows ->
                    _state.update { it.copy(playlists = rows, loading = false) }
                }
        }
    }

    override fun onAddClick() {
        Timber.i("LibraryViewModel.onAddClick: START")
        _state.update { it.copy(isAddDialogOpen = true) }
    }

    override fun onOpenSettings() {
        Timber.i("LibraryViewModel.onOpenSettings: START")
    }

    override fun reorderPlaylist(playlistId: String, newSortOrder: Int) {
        Timber.i("LibraryViewModel.reorderPlaylist: START $playlistId -> $newSortOrder")
        launch { repo.reorderPlaylist(playlistId, newSortOrder) }
    }

    override fun deletePlaylist(playlistId: String) {
        Timber.i("LibraryViewModel.deletePlaylist: START $playlistId")
        launch { deletion.delete(playlistId) }
    }

    override fun shutdownApp() {
        Timber.i("LibraryViewModel.shutdownApp: START")
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun refreshServerPlaylists() {
        Timber.i("LibraryViewModel.refreshServerPlaylists: START")
        launch { loadServerPlaylists() }
    }

    override fun restoreServerPlaylist(name: String) {
        Timber.i("LibraryViewModel.restoreServerPlaylist: START name=$name")
        launch {
            if (_state.value.restoringServerPlaylist != null) return@launch
            _state.update {
                it.copy(
                    restoringServerPlaylist = name,
                    serverPlaylistsError = null,
                )
            }
            val controller = mstreamSync
            if (controller == null) {
                _state.update {
                    it.copy(
                        restoringServerPlaylist = null,
                        serverPlaylistsError = "mStream is not configured.",
                    )
                }
                return@launch
            }
            try {
                val result = controller.prepareRestorePlaylist(name)
                // Restored tracks whose server audio was missing fall back to the
                // regular downloader; queue a sync so they get uploaded once downloads finish.
                runCatching { controller.enqueuePlaylistSync(result.playlistId) }
                    .onFailure { Timber.w(it, "LibraryViewModel.restoreServerPlaylist: mStream enqueue failed") }
                downloads.downloadAll(result.playlistId)
                _state.update {
                    it.copy(
                        restoringServerPlaylist = null,
                        serverPlaylists = it.serverPlaylists.filterNot { item -> item.name == name },
                    )
                }
                _restoreStarted.emit(result.playlistId)
                loadServerPlaylists()
            } catch (e: MStreamException) {
                _state.update {
                    it.copy(
                        restoringServerPlaylist = null,
                        serverPlaylistsError = e.userMessage(),
                    )
                }
            } catch (e: Exception) {
                Timber.e(e, "LibraryViewModel.restoreServerPlaylist: FAILED")
                _state.update {
                    it.copy(
                        restoringServerPlaylist = null,
                        serverPlaylistsError = e.message ?: "Could not restore the playlist.",
                    )
                }
            }
        }
    }

    /** Loads the server-only playlists when mStream sync is configured and enabled. */
    private suspend fun loadServerPlaylists() {
        val controller = mstreamSync
        val settingsRepository = settings
        if (controller == null || settingsRepository == null) {
            _state.update {
                it.copy(
                    serverPlaylists = emptyList(),
                    serverPlaylistsEnabled = false,
                    serverPlaylistsLoading = false,
                )
            }
            return
        }
        val enabled = runCatching { settingsRepository.getMStreamEnabled() }.getOrDefault(false)
        val configured = runCatching {
            settingsRepository.getMStreamUrl().isNotBlank() &&
                settingsRepository.getMStreamUsername().isNotBlank()
        }.getOrDefault(false)
        if (!enabled || !configured) {
            _state.update {
                it.copy(
                    serverPlaylists = emptyList(),
                    serverPlaylistsEnabled = false,
                    serverPlaylistsLoading = false,
                    serverPlaylistsError = null,
                )
            }
            return
        }
        _state.update {
            it.copy(
                serverPlaylistsEnabled = true,
                serverPlaylistsLoading = true,
                serverPlaylistsError = null,
            )
        }
        try {
            val serverPlaylists = controller.listPlaylists()
                .filterNot { it.alreadyInLibrary }
            _state.update {
                it.copy(
                    serverPlaylists = serverPlaylists,
                    serverPlaylistsLoading = false,
                )
            }
        } catch (e: MStreamException) {
            _state.update {
                it.copy(
                    serverPlaylistsLoading = false,
                    serverPlaylistsError = e.userMessage(),
                )
            }
        } catch (e: Exception) {
            Timber.w(e, "LibraryViewModel.loadServerPlaylists: FAILED")
            _state.update {
                it.copy(
                    serverPlaylistsLoading = false,
                    serverPlaylistsError = e.message ?: "Could not load server playlists.",
                )
            }
        }
    }

    /**
     * Non-contract hook used by the Add-dialog wiring to close itself.
     */
    fun closeAddDialog() {
        Timber.i("LibraryViewModel.closeAddDialog: START")
        _state.update { it.copy(isAddDialogOpen = false) }
    }

    /**
     * Maps a database [PlaylistEntity] and its live [DownloadProgress] onto
     * a render-ready [PlaylistUi] row.
     *
     * @param entity the playlist row from the database.
     * @param progress the current download progress for this playlist.
     */
    private fun mapPlaylist(entity: PlaylistEntity, progress: DownloadProgress): PlaylistUi {
        val downloaded = progress.downloaded
        val isRunning = progress.state == DownloadRunState.RUNNING
        return PlaylistUi(
            id = entity.id,
            name = entity.name,
            owner = entity.owner.orEmpty(),
            coverUrl = entity.coverUrl,
            coverArtLocalPath = entity.coverArtLocalPath,
            trackCount = entity.trackCount,
            downloadedCount = downloaded,
            status = if (isRunning) UiPlaylistStatus.DOWNLOADING else entity.status.toUi(),
            origin = entity.origin,
            progressPercent = if (isRunning) progress.overallPercent.toInt() else null,
            lastSyncedAt = entity.lastSyncedAt,
        )
    }
}
