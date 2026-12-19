package xyz.botolog.ghostify.ui.viewmodel

import xyz.botolog.ghostify.data.db.entity.isUnavailablePlaceholder
import xyz.botolog.ghostify.data.model.PlaylistOrigin
import xyz.botolog.ghostify.data.model.SongStatus as DataSongStatus
import xyz.botolog.ghostify.data.repo.DeletePlaylistUseCase
import xyz.botolog.ghostify.data.repo.PlaylistRepository
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.data.repo.SongRepository
import xyz.botolog.ghostify.download.DownloadManager
import xyz.botolog.ghostify.download.DownloadRunState
import xyz.botolog.ghostify.mstream.MStreamSyncController
import xyz.botolog.ghostify.mstream.MStreamSyncOutcome
import xyz.botolog.ghostify.player.PlayerController
import xyz.botolog.ghostify.sync.SyncException
import xyz.botolog.ghostify.sync.SyncUseCase
import xyz.botolog.ghostify.ui.contract.PlaylistDetailContract
import xyz.botolog.ghostify.ui.contract.PlaylistDetailContract.PlaylistDetailUiState
import xyz.botolog.ghostify.ui.model.TrackUi
import xyz.botolog.ghostify.ui.playlist.PlaylistSortSpec
import xyz.botolog.ghostify.ui.playlist.isStoredOrder
import xyz.botolog.ghostify.ui.playlist.orderedBy
import xyz.botolog.ghostify.ui.playlist.sortedTrackIds
import xyz.botolog.ghostify.ui.playlist.storedSortSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update

/**
 * Backs the Playlist detail screen: playlist metadata, the ordered track list
 * merged with live download progress, and the top actions (play / download /
 * re-sync / retry).
 *
 * Concurrency safety: "download all" is single-flight inside the [DownloadManager]
 * (a duplicate press is a benign no-op); "re-sync" is guarded by an in-VM flag and
 * is safe to run while a download is active (the SyncUseCase only enqueues PENDING
 * tracks); "play" only builds a queue from DOWNLOADED tracks.
 *
 * Sorting is persisted, not cosmetic: a committed sort rewrites the `songs.position`
 * values so the database — not the composable — is the source of the track order.
 * Writes to that column are serialised by [orderMutex] and coalesced through
 * [sortRequests], so a sort, a manual drag and a sort-after-sync can never
 * interleave. The playback queue is intentionally never reordered: it keeps the
 * order it was built with until the playlist is started again.
 *
 * @property playlistId the database id of the playlist to display.
 * @property repo playlist persistence layer.
 * @property songRepo song persistence layer.
 * @property downloads download orchestration layer.
 * @property syncer re-sync use case for playlists.
 * @property player media playback controller.
 * @property deletion full playlist deletion (rows, media files, artwork, player state).
 */
class PlaylistDetailViewModel(
    private val playlistId: String,
    private val repo: PlaylistRepository,
    private val songRepo: SongRepository,
    private val downloads: DownloadManager,
    private val syncer: SyncUseCase,
    private val player: PlayerController,
    private val deletion: DeletePlaylistUseCase,
    private val mstreamSync: MStreamSyncController? = null,
    private val settings: SettingsRepository? = null,
) : ContractViewModel(), PlaylistDetailContract {

    private val _state = MutableStateFlow(PlaylistDetailUiState(playlistId = playlistId))
    override val state: StateFlow<PlaylistDetailUiState> = _state.asStateFlow()

    private val _deleted = MutableSharedFlow<Unit>()
    override val deleted: SharedFlow<Unit> = _deleted.asSharedFlow()

    /**
     * The committed sort (field + direction). Held here rather than in the
     * composable so a sort survives configuration changes and so a sync
     * completion knows which order to re-apply.
     *
     * Seeded from the playlist row's own `sort_field` / `sort_descending` columns, so
     * opening a playlist shows the order it was last saved with.
     */
    private val _sortMode = MutableStateFlow(PlaylistSortSpec())
    override val sortMode: StateFlow<PlaylistSortSpec> = _sortMode.asStateFlow()

    /**
     * `true` once a sort has been committed in this session.
     *
     * The sort sheet is the only writer of the playlist's sort columns, so after a commit
     * this ViewModel — not the row it reads back — is the authority: the row is being
     * written to match [sortMode], and adopting the pre-commit value from a row re-read
     * during the write would drop the sort the user just chose.
     */
    private var sortCommittedLocally = false

    /**
     * Serialises every write to `songs.position` (sort persistence vs. a manual
     * drag) so a reorder can never be lost to a concurrent sort batch.
     */
    private val orderMutex = Mutex()

    /**
     * Conflated sort-persistence requests.
     *
     * A single consumer drains this channel, so exactly one sort batch runs at a
     * time and any request that arrives while one is in flight replaces the
     * pending one — repeated sync completions coalesce into one job for the
     * latest track list instead of queueing stale work.
     */
    private val sortRequests = Channel<PlaylistSortSpec>(Channel.CONFLATED)

    /** Tracks whether a sync operation is currently in progress. */
    private val syncing = MutableStateFlow(false)

    /** Holds the most recent load or sync error message. */
    private val error = MutableStateFlow<String?>(null)

    /** Cached tracks list — only rebuilt when the underlying songs change. */
    private var cachedTracks: List<TrackUi> = emptyList()
    private var lastSongsHash: Int = 0
    private var cachedTotalDurationMs: Long = 0L
    private var cachedTotalFileSizeBytes: Long = 0L
    private val fileSizeCache = mutableMapOf<String, Long>()

    init {
        Timber.i("PlaylistDetailViewModel: init")
        launch {
            val hideFailedSongsFlow = settings?.observeHideFailedSongs() ?: flowOf(false)
            combine(
                repo.observePlaylist(playlistId),
                repo.observeSongs(playlistId),
                combine(downloads.observeProgress(playlistId), hideFailedSongsFlow) { progress, hide ->
                    progress to hide
                },
                syncing,
                error,
            ) { playlist, songs, progressAndHide, isSyncing, loadError ->
                val (progress, hideFailedSongs) = progressAndHide
                val visibleSongs = songs
                    .filterNot { it.isUnavailablePlaceholder() }
                    .filterNot { hideFailedSongs && it.status == DataSongStatus.FAILED }
                val songsHash = visibleSongs.hashCode()
                if (songsHash != lastSongsHash) {
                    lastSongsHash = songsHash
                    cachedTracks = visibleSongs.sortedBy { it.position }.map { it.toTrackUi() }
                    cachedTotalDurationMs = visibleSongs.sumOf { it.durationMs.toLong() }
                    cachedTotalFileSizeBytes = withContext(Dispatchers.IO) {
                        visibleSongs.sumOf { song ->
                            song.fileSize ?: fileSizeCache.getOrPut(song.id) {
                                song.filePath?.let { path ->
                                    try {
                                        val file = File(path)
                                        if (file.exists()) file.length() else 0L
                                    } catch (_: Exception) {
                                        0L
                                    }
                                } ?: 0L
                            }
                        }
                    }
                }
                playlist?.let { adoptStoredSort(it) }
                mapToUi(playlist, progress, isSyncing, loadError)
            }
                .distinctUntilChanged()
                // The combine transform rebuilds a TrackUi per song and is driven
                // by every download status change; run the dedupe and the mapping
                // on Default so a 1300-track playlist never blocks Main while a
                // download streams.
                .flowOn(Dispatchers.Default)
                .catch { e ->
                    Timber.e(e, "PlaylistDetailViewModel: playlist stream FAILED")
                    _state.update {
                        it.copy(
                            loading = false,
                            error = e.message ?: PLAYLIST_LOAD_ERROR,
                        )
                    }
                }
                .collect { _state.value = it }
        }
        launch {
            for (specification in sortRequests) {
                persistSort(specification)
            }
        }
    }

    override fun commitSort(specification: PlaylistSortSpec) {
        Timber.i("PlaylistDetailViewModel.commitSort: $specification")
        _sortMode.value = specification
        sortCommittedLocally = true
        sortRequests.trySend(specification)
    }

    /**
     * Adopts the sort stored on the playlist row as the active sort.
     *
     * Runs on every playlist emission until a sort is committed in this session, so a
     * playlist saved with e.g. "Artist, descending" comes back sorted that way — and keeps
     * re-applying that order after a sync. A playlist that was never sorted resolves to
     * playlist order ascending, which is exactly the order its positions already hold, so
     * nothing is rewritten for it.
     *
     * Adoption never triggers a write: the positions were persisted when the sort was
     * committed, so re-sorting on open would be pure churn. After [commitSort] this
     * ViewModel keeps its own choice instead (see [sortCommittedLocally]).
     *
     * @param playlist the playlist row as it was just read from the database.
     */
    private fun adoptStoredSort(playlist: xyz.botolog.ghostify.data.db.entity.PlaylistEntity) {
        if (sortCommittedLocally) return
        val stored = storedSortSpec(playlist.sortField, playlist.sortDescending)
        if (stored == _sortMode.value) return
        Timber.i("PlaylistDetailViewModel.adoptStoredSort: $stored")
        _sortMode.value = stored
    }

    override fun downloadAll() {
        Timber.i("PlaylistDetailViewModel.downloadAll: START")
        val controller = mstreamSync
        if (controller == null) {
            downloads.downloadAll(playlistId)
            return
        }
        launch {
            runCatching { controller.enqueuePlaylistSync(playlistId) }
                .onFailure { Timber.w(it, "PlaylistDetailViewModel.downloadAll: mStream enqueue failed") }
            downloads.downloadAll(playlistId)
        }
    }

    override fun sync() {
        Timber.i("PlaylistDetailViewModel.sync: START")
        if (syncing.value) return
        launch {
            syncing.value = true
            try {
                val playlist = repo.getPlaylist(playlistId)
                if (playlist?.origin == PlaylistOrigin.MSTREAM) {
                    val controller = mstreamSync
                    if (controller == null) {
                        error.value = "mStream is not configured."
                    } else {
                        val outcome = controller.syncPlaylist(playlistId)
                        Timber.i("PlaylistDetailViewModel.sync: mStream outcome=%s", outcome::class.simpleName)
                        when (outcome) {
                            is MStreamSyncOutcome.Success -> error.value = null
                            is MStreamSyncOutcome.Failed -> error.value = outcome.message
                            MStreamSyncOutcome.Disabled -> error.value = "Enable mStream sync in Settings first."
                        }
                    }
                    val hasMissingAudio = runCatching {
                        repo.getSongs(playlistId).any {
                            it.status == DataSongStatus.PENDING || it.status == DataSongStatus.FAILED
                        }
                    }.getOrDefault(false)
                    if (hasMissingAudio) {
                        // Re-uploads tracks that fall back to the regular downloader once
                        // the download run completes.
                        runCatching { controller?.enqueuePlaylistSync(playlistId) }
                        downloads.downloadAll(playlistId)
                    }
                    return@launch
                }
                val result = syncer.syncPlaylist(playlistId)
                val hasDownloads = result.added > 0 || result.requeued > 0
                val controller = mstreamSync
                if (hasDownloads && controller != null) {
                    // Queue the mStream sync before downloads start so the post-download
                    // hook uploads the newly downloaded tracks even if this screen closes.
                    runCatching { controller.enqueuePlaylistSync(playlistId) }
                        .onFailure { Timber.w(it, "PlaylistDetailViewModel.sync: mStream enqueue failed") }
                }
                if (hasDownloads) {
                    downloads.downloadAll(playlistId)
                }
                error.value = null
                sortRequests.trySend(_sortMode.value)
                if (controller != null && !hasDownloads) {
                    // No download run will follow, so push the synced playlist now.
                    val outcome = controller.syncPlaylist(playlistId)
                    Timber.i("PlaylistDetailViewModel.sync: mStream outcome=%s", outcome::class.simpleName)
                    if (outcome is MStreamSyncOutcome.Failed) {
                        Timber.w("PlaylistDetailViewModel.sync: mStream sync failed: ${outcome.message}")
                        error.value = outcome.message
                    }
                    if (outcome == MStreamSyncOutcome.Disabled) {
                        error.value = "Enable mStream sync in Settings first."
                    }
                }
            } catch (e: SyncException) {
                Timber.e(e, "PlaylistDetailViewModel.sync: FAILED")
                error.value = e.message ?: SYNC_FAILED_ERROR
            } catch (e: Exception) {
                Timber.e(e, "PlaylistDetailViewModel.sync: FAILED")
                error.value = e.message ?: SYNC_FAILED_ERROR
            } finally {
                syncing.value = false
            }
        }
    }

    override fun playAll() {
        Timber.i("PlaylistDetailViewModel.playAll: START")
        launch {
            val batchSize = 200
            val firstBatch = songRepo.getDownloadedSongsBatch(playlistId, batchSize, 0)
                .filterNot { it.isUnavailablePlaceholder() }
                .filter { it.status == DataSongStatus.DOWNLOADED && !it.filePath.isNullOrBlank() }
                .sortedBy { it.position }
                .map { it.toPlayerSong() }
            player.playPlaylistLazy(
                initialBatch = firstBatch,
                playlistId = playlistId,
                loadMore = { offset ->
                    val raw = songRepo.getDownloadedSongsBatch(playlistId, batchSize, offset)
                    if (raw.isEmpty()) return@playPlaylistLazy null
                    raw.filterNot { it.isUnavailablePlaceholder() }
                        .filter { it.status == DataSongStatus.DOWNLOADED && !it.filePath.isNullOrBlank() }
                        .sortedBy { it.position }
                        .map { it.toPlayerSong() }
                },
            )
        }
    }

    override fun retryTrack(trackId: String) {
        Timber.i("PlaylistDetailViewModel.retryTrack: START")
        launch {
            val song = songRepo.getSong(trackId) ?: return@launch
            if (song.playlistId != playlistId) return@launch
            songRepo.setStatus(listOf(trackId), DataSongStatus.PENDING)
            runCatching { mstreamSync?.enqueuePlaylistSync(playlistId) }
            downloads.downloadAll(playlistId)
        }
    }

    override fun addToQueue(trackId: String) {
        Timber.i("PlaylistDetailViewModel.addToQueue: trackId=$trackId")
        launch {
            val song = songRepo.getSong(trackId) ?: return@launch
            if (song.status != DataSongStatus.DOWNLOADED || song.filePath.isNullOrBlank()) {
                Timber.w("addToQueue: song $trackId is not downloaded, skipping")
                return@launch
            }
            val coreItem = xyz.botolog.ghostify.player.core.QueueItem(
                songId = song.id,
                title = song.title,
                artist = song.artists,
                album = song.album.orEmpty(),
                durationMs = song.durationMs.toLong(),
                filePath = song.filePath,
                indexInQueue = 0,
                coverUrl = song.coverUrl,
                coverArtLocalPath = song.coverArtLocalPath,
            )
            // A user-queued song is not the current item, so its media item must carry no
            // artworkData (media3 decodes every queued item's art). PlayerController resolves
            // and caches the cover from coverArtLocalPath and applies it on transition.
            val mediaItem = xyz.botolog.ghostify.player.MediaItemMapper.toMediaItem(coreItem, null)
            player.addToQueueNext(song.id, mediaItem, song.coverUrl, song.coverArtLocalPath)
        }
    }

    override fun playFromSong(songId: String) {
        Timber.i("PlaylistDetailViewModel.playFromSong: START $songId")
        launch {
            val batchSize = 200
            val firstBatch = songRepo.getDownloadedSongsBatch(playlistId, batchSize, 0)
                .filterNot { it.isUnavailablePlaceholder() }
                .filter { it.status == DataSongStatus.DOWNLOADED && !it.filePath.isNullOrBlank() }
                .sortedBy { it.position }
                .map { it.toPlayerSong() }
            player.playPlaylistLazy(
                initialBatch = firstBatch,
                startSongId = songId,
                playlistId = playlistId,
                loadMore = { offset ->
                    val raw = songRepo.getDownloadedSongsBatch(playlistId, batchSize, offset)
                    if (raw.isEmpty()) return@playPlaylistLazy null
                    raw.filterNot { it.isUnavailablePlaceholder() }
                        .filter { it.status == DataSongStatus.DOWNLOADED && !it.filePath.isNullOrBlank() }
                        .sortedBy { it.position }
                        .map { it.toPlayerSong() }
                },
            )
        }
    }

    override fun downloadSong(trackId: String) {
        Timber.i("PlaylistDetailViewModel.downloadSong: START $trackId")
        launch {
            songRepo.setStatus(listOf(trackId), DataSongStatus.PENDING)
            runCatching { mstreamSync?.enqueuePlaylistSync(playlistId) }
            downloads.downloadAll(playlistId)
        }
    }

    override fun reorderSong(songId: String, newPosition: Int) {
        Timber.i("PlaylistDetailViewModel.reorderSong: START $songId -> $newPosition")
        launch {
            orderMutex.withLock { repo.reorderSong(songId, newPosition) }
        }
    }

    override fun deleteSong(trackId: String) {
        Timber.i("PlaylistDetailViewModel.deleteSong: START $trackId")
        launch {
            val song = songRepo.getSong(trackId) ?: return@launch
            songRepo.delete(song)
            repo.refreshTrackCount(playlistId)
        }
    }

    override fun deletePlaylist() {
        Timber.i("PlaylistDetailViewModel.deletePlaylist: START $playlistId")
        launch {
            val playlist = repo.getPlaylist(playlistId)
            val serverName = playlist?.mstreamPlaylistName?.takeIf { it.isNotBlank() }
                ?: playlist?.spotifyId?.takeIf {
                    playlist.origin == PlaylistOrigin.MSTREAM && it.isNotBlank()
                }
            deletion.delete(playlistId)
            if (serverName != null) {
                mstreamSync?.deletePlaylistInBackground(serverName)
            }
            _deleted.emit(Unit)
        }
    }

    override fun renamePlaylist(newName: String) {
        Timber.i("PlaylistDetailViewModel.renamePlaylist: START $playlistId -> $newName")
        launch {
            val playlist = repo.getPlaylist(playlistId) ?: return@launch
            repo.updatePlaylist(playlist.copy(name = newName))
        }
    }

    /**
     * Rewrites the playlist's stored `position` values so the database reflects
     * [specification] — the database is the source of truth from here on — and saves
     * [specification] itself on the playlist row so it survives leaving the screen.
     *
     * Runs on the single [sortRequests] consumer, serialised against manual
     * reorders by [orderMutex]. The order is always computed from a *fresh* read
     * of the complete track set (not the cached UI list) so a sync that landed
     * moments ago is fully covered, and the write is skipped when the stored
     * order already matches, so a repeated sort does no work.
     *
     * The sort itself is recorded first, even when it is the stored order: switching back
     * to playlist order has to be remembered too, otherwise re-opening the playlist would
     * re-apply the previous sort.
     *
     * The playback queue is never touched here: it keeps whatever order it was
     * built with until the playlist is started again.
     */
    private suspend fun persistSort(specification: PlaylistSortSpec) {
        orderMutex.withLock {
            try {
                repo.saveTrackSort(
                    playlistId = playlistId,
                    field = specification.option.storageValue,
                    descending = specification.descending,
                )
                applySortToPositions(specification)
            } catch (e: Exception) {
                Timber.e(e, "PlaylistDetailViewModel.persistSort: FAILED for $specification")
            }
        }
    }

    /**
     * Rewrites `songs.position` to match [specification], skipping the write entirely when
     * the specification asks for the order the database already holds.
     */
    private suspend fun applySortToPositions(specification: PlaylistSortSpec) {
        if (specification.isStoredOrder()) {
            Timber.i("PlaylistDetailViewModel.applySortToPositions: stored order, nothing to write")
            return
        }
        val songs = songRepo.getSongs(playlistId)
            .filterNot { it.isUnavailablePlaceholder() }
        if (songs.size < 2) return
        val orderedIds = sortedTrackIds(songs.map { it.toTrackUi() }, specification)
        val changed = repo.applySongOrder(playlistId, orderedIds)
        Timber.i("PlaylistDetailViewModel.applySortToPositions: $specification changed=$changed")
        if (changed) {
            _state.update { current -> current.copy(tracks = current.tracks.orderedBy(orderedIds)) }
        }
    }

    /**
     * Returns all downloaded songs in this playlist, sorted by position.
     */
    private suspend fun getDownloadedSongs() = songRepo.getSongs(playlistId)
        .filterNot { it.isUnavailablePlaceholder() }
        .filter { it.status == DataSongStatus.DOWNLOADED && !it.filePath.isNullOrBlank() }
        .sortedBy { it.position }
        .map { it.toPlayerSong() }

    /**
     * Builds a [PlaylistDetailUiState] by merging database data, download progress,
     * and transient flags into a single snapshot.
     *
     * @param playlist the playlist entity, or `null` if not found.
     * @param progress the current download progress (always present while the screen is open).
     * @param isSyncing whether a sync operation is in progress.
     * @param loadError the most recent error message, or `null`.
     */
    private fun mapToUi(
        playlist: xyz.botolog.ghostify.data.db.entity.PlaylistEntity?,
        progress: xyz.botolog.ghostify.download.DownloadProgress,
        isSyncing: Boolean,
        loadError: String?,
    ): PlaylistDetailUiState {
        if (playlist == null) {
            return PlaylistDetailUiState(
                playlistId = playlistId,
                loading = false,
                error = loadError ?: PLAYLIST_NOT_FOUND_ERROR,
            )
        }
        // `downloaded` is precomputed once per progress emission; counting the
        // cached TrackUi list here instead was an O(N) pass on every emission.
        val downloaded = progress.downloaded
        val isRunning = progress.state == DownloadRunState.RUNNING
        return PlaylistDetailUiState(
            playlistId = playlistId,
            name = playlist.name,
            coverUrl = playlist.coverUrl,
            coverArtLocalPath = playlist.coverArtLocalPath,
            tracks = cachedTracks,
            downloadedCount = downloaded.coerceAtMost(cachedTracks.size),
            trackCount = cachedTracks.size,
            loading = false,
            isDownloadingAll = isRunning,
            downloadAllProgress = if (isRunning) progress.overallPercent.toInt() else null,
            isSyncing = isSyncing,
            error = loadError,
            origin = playlist.origin.name,
            createdAt = playlist.createdAt,
            lastSyncedAt = playlist.lastSyncedAt,
            owner = playlist.owner ?: "",
            spotifyId = playlist.spotifyId,
            totalDurationMs = cachedTotalDurationMs,
            totalFileSizeBytes = cachedTotalFileSizeBytes,
        )
    }

    companion object {
        /** Error message shown when the playlist cannot be loaded from the database. */
        private const val PLAYLIST_NOT_FOUND_ERROR = "Playlist not found."

        /** Error message shown when the playlist stream fails. */
        private const val PLAYLIST_LOAD_ERROR = "Could not load the playlist."

        /** Error message shown when a sync operation fails without a specific message. */
        private const val SYNC_FAILED_ERROR = "Sync failed."
    }
}
