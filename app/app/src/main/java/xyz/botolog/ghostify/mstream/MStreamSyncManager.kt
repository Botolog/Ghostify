package xyz.botolog.ghostify.mstream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import xyz.botolog.ghostify.data.db.TransactionRunner
import xyz.botolog.ghostify.data.db.dao.PlaylistDao
import xyz.botolog.ghostify.data.db.dao.SongDao
import xyz.botolog.ghostify.data.db.entity.PlaylistEntity
import xyz.botolog.ghostify.data.db.entity.SongEntity
import xyz.botolog.ghostify.data.db.entity.isUnavailablePlaceholder
import xyz.botolog.ghostify.data.model.PlaylistOrigin
import xyz.botolog.ghostify.data.model.PlaylistStatus
import xyz.botolog.ghostify.data.model.SongStatus
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.file.MusicStore
import timber.log.Timber
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * mStream operations consumed by the UI layer.
 *
 * Kept separate from [MStreamSyncManager] so Settings and Playlist-detail
 * ViewModels can be unit-tested with a small in-memory fake.
 */
interface MStreamSyncController {
    /** Authenticates with the supplied settings without persisting them. */
    suspend fun testConnection(baseUrl: String, username: String, credential: String): MStreamSession

    /** Uploads a local playlist's audio and saves its server playlist. */
    suspend fun syncPlaylist(playlistId: String): MStreamSyncOutcome

    /** Syncs every local Spotify/YouTube playlist to the server. */
    suspend fun syncAllPlaylists(): MStreamBatchSyncResult

    /** Lists server playlists and whether each is already linked locally. */
    suspend fun listPlaylists(): List<MStreamServerPlaylistInfo>

    /** Restores a playlist from the server and downloads missing audio. */
    suspend fun restorePlaylist(name: String): MStreamRestoreResult

    /**
     * Creates/merges the local playlist rows without downloading audio, so the
     * caller can queue them through [DownloadManager] with per-track progress.
     */
    suspend fun prepareRestorePlaylist(name: String): MStreamRestoreResult =
        restorePlaylist(name)

    /** Deletes a linked server playlist after a local playlist deletion. */
    suspend fun deletePlaylist(name: String): MStreamSyncOutcome = MStreamSyncOutcome.Disabled

    /** Deletes a linked server playlist in an app-lifetime scope. */
    fun deletePlaylistInBackground(name: String) = Unit

    /**
     * Persists [playlistId] in the pending-sync queue. No network work is done;
     * the queue is processed by [startPendingSyncInBackground], a completed
     * download run, or the next app launch.
     */
    suspend fun enqueuePlaylistSync(playlistId: String) = Unit

    /** Persists every local (non-mStream-origin) playlist in the pending-sync queue. */
    suspend fun enqueueAllPlaylistsSync() = Unit

    /** Clears the persisted pending-sync queue and cancels any background pass. */
    suspend fun clearPendingSync() = Unit

    /** Processes the persisted pending-sync queue (used on app start). */
    suspend fun resumePendingSync(): MStreamBatchSyncResult = MStreamBatchSyncResult()

    /** Launches [resumePendingSync] on an app-lifetime background scope. */
    fun startPendingSyncInBackground() = Unit

    /**
     * Syncs [playlistId] only if it is still in the pending-sync queue. Used by
     * the post-download hook so only explicitly queued playlists are uploaded.
     */
    suspend fun syncPendingPlaylist(playlistId: String): MStreamSyncOutcome? = null
}

/**
 * Coordinates playlist sync and restore with the mStream server.
 *
 * The manager owns all persistence glue: reading settings + the encrypted
 * credential store, uploading downloaded local audio, atomically saving the
 * server playlist, linking local rows to server names, and re-downloading
 * missing audio for restored playlists. HTTP itself lives in [MStreamRemote].
 */
class MStreamSyncManager(
    private val settings: SettingsRepository,
    private val credentialStore: MStreamCredentialStore,
    private val playlistDao: PlaylistDao,
    private val songDao: SongDao,
    private val transactions: TransactionRunner,
    private val musicStore: MusicStore,
    private val remoteFactory: (MStreamConfig) -> MStreamRemote = { config ->
        MStreamClient(config.baseUrl, config.username, config.credential)
    },
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : MStreamSyncController {

    /** App-lifetime scope so a mirror delete survives the detail screen closing. */
    private val backgroundScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    /** Serializes sync passes so pending-queue updates never race. */
    private val syncMutex = Mutex()

    @Volatile
    private var backgroundSyncJob: Job? = null

    override suspend fun testConnection(
        baseUrl: String,
        username: String,
        credential: String,
    ): MStreamSession = withContext(ioDispatcher) {
        if (baseUrl.isBlank() || username.isBlank() || credential.isBlank()) {
            throw MStreamException(
                MStreamErrorKind.NOT_CONFIGURED,
                "Enter the mStream server URL, username, and password.",
            )
        }
        val normalized = MStreamUrl.normalizeBaseUrl(baseUrl)
        val config = MStreamConfig(
            baseUrl = normalized,
            username = username.trim(),
            credential = credential,
            library = "",
            enabled = false,
        )
        val remote = remoteFactory(config)
        val session = remote.authenticate()
        val uploadsAllowed = try {
            remote.uploadsAllowed()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            true
        }
        session.copy(uploadsAllowed = uploadsAllowed)
    }

    override suspend fun syncPlaylist(playlistId: String): MStreamSyncOutcome = withContext(ioDispatcher) {
        val config = loadConfig()
        // Unconfigured and explicitly-disabled are both a silent no-op on
        // automatic sync paths; "Sync now" in Settings reports configuration
        // problems explicitly via syncAllPlaylists().
        if (config == null || !config.enabled) return@withContext MStreamSyncOutcome.Disabled
        syncMutex.withLock {
            // Persist the request before touching the network so process death
            // mid-sync leaves it queued for the next launch.
            addPendingLocked(playlistId)
            val outcome = runPlaylistSync(config, remoteFactory(config), playlistId)
            if (outcome is MStreamSyncOutcome.Success) removePendingLocked(playlistId)
            outcome
        }
    }

    override suspend fun syncAllPlaylists(): MStreamBatchSyncResult = withContext(ioDispatcher) {
        val config = loadConfig()
        if (config == null) {
            return@withContext MStreamBatchSyncResult(failures = listOf("mStream is not configured."))
        }
        if (!config.enabled) {
            return@withContext MStreamBatchSyncResult(
                failures = listOf("Enable mStream sync in Settings first."),
            )
        }
        syncMutex.withLock {
            try {
                val playlists = playlistDao.observeAll().first()
                    .filter { it.origin != PlaylistOrigin.MSTREAM }
                val pending = loadPendingSyncIdsLocked()
                pending.addAll(playlists.map { it.id })
                savePendingSyncIdsLocked(pending)
                val remote = remoteFactory(config)
                val session = remote.authenticate()
                var playlistsSynced = 0
                var tracksUploaded = 0
                val failures = mutableListOf<String>()
                for (playlist in playlists) {
                    when (val outcome = syncPlaylistWith(config, remote, playlist.id, session.vpaths)) {
                        is MStreamSyncOutcome.Success -> {
                            playlistsSynced++
                            tracksUploaded += outcome.uploadedTracks
                            removePendingLocked(playlist.id)
                        }
                        is MStreamSyncOutcome.Failed -> failures += "${playlist.name}: ${outcome.message}"
                        MStreamSyncOutcome.Disabled -> Unit
                    }
                }
                MStreamBatchSyncResult(
                    playlistsSynced = playlistsSynced,
                    tracksUploaded = tracksUploaded,
                    failures = failures,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: MStreamException) {
                MStreamBatchSyncResult(failures = listOf(e.userMessage()))
            } catch (e: Exception) {
                Timber.w(e, "MStreamSyncManager.syncAllPlaylists: FAILED")
                MStreamBatchSyncResult(failures = listOf(e.message ?: "mStream sync failed."))
            }
        }
    }

    override suspend fun enqueuePlaylistSync(playlistId: String) = withContext(ioDispatcher) {
        if (playlistId.isBlank()) return@withContext
        val config = loadConfig() ?: return@withContext
        if (!config.enabled) return@withContext
        syncMutex.withLock { addPendingLocked(playlistId) }
    }

    override suspend fun enqueueAllPlaylistsSync() = withContext(ioDispatcher) {
        // Called right when the user enables sync; intentionally does not require
        // the enabled flag to be written first so the queue survives a crash
        // between the two writes.
        loadConfig() ?: return@withContext
        syncMutex.withLock {
            val ids = playlistDao.observeAll().first()
                .filter { it.origin != PlaylistOrigin.MSTREAM }
                .map { it.id }
            if (ids.isEmpty()) return@withLock
            val pending = loadPendingSyncIdsLocked()
            pending.addAll(ids)
            savePendingSyncIdsLocked(pending)
        }
    }

    override suspend fun clearPendingSync() = withContext(ioDispatcher) {
        backgroundSyncJob?.cancel()
        backgroundSyncJob = null
        settings.setMStreamPendingSyncPlaylistIds(emptyList())
    }

    override suspend fun resumePendingSync(): MStreamBatchSyncResult = withContext(ioDispatcher) {
        syncMutex.withLock {
            val pending = loadPendingSyncIdsLocked()
            if (pending.isEmpty()) return@withContext MStreamBatchSyncResult()
            val config = loadConfig()
            if (config == null || !config.enabled) return@withContext MStreamBatchSyncResult()
            val remote = remoteFactory(config)
            val session = try {
                remote.authenticate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MStreamException) {
                return@withContext MStreamBatchSyncResult(failures = listOf(e.userMessage()))
            } catch (e: Exception) {
                Timber.w(e, "MStreamSyncManager.resumePendingSync: auth FAILED")
                return@withContext MStreamBatchSyncResult(
                    failures = listOf(e.message ?: "mStream sync failed."),
                )
            }
            var playlistsSynced = 0
            var tracksUploaded = 0
            val failures = mutableListOf<String>()
            for (playlistId in pending.toList()) {
                val playlist = playlistDao.getById(playlistId)
                if (playlist == null) {
                    removePendingLocked(playlistId)
                    continue
                }
                val songs = songDao.getSongsForPlaylist(playlistId)
                if (songs.any { it.status == SongStatus.QUEUED || it.status == SongStatus.DOWNLOADING }) {
                    // An active download run will queue/complete the sync when it ends.
                    Timber.i("MStreamSyncManager.resumePendingSync: deferring %s (download active)", playlistId)
                    continue
                }
                when (val outcome = syncPlaylistWith(config, remote, playlistId, session.vpaths)) {
                    is MStreamSyncOutcome.Success -> {
                        playlistsSynced++
                        tracksUploaded += outcome.uploadedTracks
                        removePendingLocked(playlistId)
                    }
                    is MStreamSyncOutcome.Failed -> failures += "${playlist.name}: ${outcome.message}"
                    MStreamSyncOutcome.Disabled -> Unit
                }
            }
            MStreamBatchSyncResult(
                playlistsSynced = playlistsSynced,
                tracksUploaded = tracksUploaded,
                failures = failures,
            )
        }
    }

    override fun startPendingSyncInBackground() {
        if (backgroundSyncJob?.isActive == true) return
        backgroundSyncJob = backgroundScope.launch {
            try {
                val result = resumePendingSync()
                if (result.failures.isNotEmpty()) {
                    Timber.w("MStreamSyncManager: background sync failures: %s", result.failures)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "MStreamSyncManager: background pending sync FAILED")
            }
        }
    }

    override suspend fun syncPendingPlaylist(playlistId: String): MStreamSyncOutcome? =
        withContext(ioDispatcher) {
            val config = loadConfig()
            if (config == null || !config.enabled) return@withContext null
            syncMutex.withLock {
                if (playlistId !in loadPendingSyncIdsLocked()) return@withContext null
                val outcome = runPlaylistSync(config, remoteFactory(config), playlistId)
                if (outcome is MStreamSyncOutcome.Success) removePendingLocked(playlistId)
                outcome
            }
        }

    private suspend fun runPlaylistSync(
        config: MStreamConfig,
        remote: MStreamRemote,
        playlistId: String,
    ): MStreamSyncOutcome = try {
        if (playlistDao.getById(playlistId) == null) {
            removePendingLocked(playlistId)
            MStreamSyncOutcome.Failed("Playlist not found.")
        } else {
            syncPlaylistWith(config, remote, playlistId)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: MStreamException) {
        MStreamSyncOutcome.Failed(e.userMessage())
    } catch (e: Exception) {
        Timber.w(e, "MStreamSyncManager.syncPlaylist: FAILED")
        MStreamSyncOutcome.Failed(e.message ?: "mStream sync failed.")
    }

    private suspend fun loadPendingSyncIdsLocked(): LinkedHashSet<String> =
        LinkedHashSet(settings.getMStreamPendingSyncPlaylistIds())

    private suspend fun savePendingSyncIdsLocked(ids: Collection<String>) {
        settings.setMStreamPendingSyncPlaylistIds(ids)
    }

    private suspend fun addPendingLocked(playlistId: String) {
        if (playlistId.isBlank()) return
        val pending = loadPendingSyncIdsLocked()
        if (pending.add(playlistId)) savePendingSyncIdsLocked(pending)
    }

    private suspend fun removePendingLocked(playlistId: String) {
        val pending = loadPendingSyncIdsLocked()
        if (pending.remove(playlistId)) savePendingSyncIdsLocked(pending)
    }

    override suspend fun listPlaylists(): List<MStreamServerPlaylistInfo> = withContext(ioDispatcher) {
        val config = requireConfig()
        val remote = remoteFactory(config)
        val names = remote.listPlaylists()
        val local = playlistDao.observeAll().first()
        val linked = local.mapNotNull { playlist ->
            playlist.mstreamPlaylistName?.takeIf { it.isNotBlank() }
                ?: playlist.spotifyId.takeIf { playlist.origin == PlaylistOrigin.MSTREAM && it.isNotBlank() }
        }.toSet()
        names.map { name ->
            MStreamServerPlaylistInfo(name = name, alreadyInLibrary = name in linked)
        }
    }

    override suspend fun deletePlaylist(name: String): MStreamSyncOutcome = withContext(ioDispatcher) {
        if (name.isBlank()) return@withContext MStreamSyncOutcome.Disabled
        val config = loadConfig()
        if (config == null || !config.enabled) return@withContext MStreamSyncOutcome.Disabled
        return@withContext try {
            remoteFactory(config).deletePlaylist(name)
            MStreamSyncOutcome.Success(
                serverPlaylistName = name,
                uploadedTracks = 0,
                savedTracks = 0,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: MStreamException) {
            MStreamSyncOutcome.Failed(e.userMessage())
        } catch (e: Exception) {
            Timber.w(e, "MStreamSyncManager.deletePlaylist: FAILED")
            MStreamSyncOutcome.Failed(e.message ?: "mStream playlist deletion failed.")
        }
    }

    override fun deletePlaylistInBackground(name: String) {
        if (name.isBlank()) return
        backgroundScope.launch {
            when (val outcome = deletePlaylist(name)) {
                is MStreamSyncOutcome.Failed ->
                    Timber.w("MStreamSyncManager.deletePlaylist: %s", outcome.message)
                is MStreamSyncOutcome.Success -> Timber.i(
                    "MStreamSyncManager.deletePlaylist: removed %s",
                    outcome.serverPlaylistName,
                )
                MStreamSyncOutcome.Disabled -> Unit
            }
        }
    }

    override suspend fun restorePlaylist(name: String): MStreamRestoreResult =
        restorePlaylistInternal(name, downloadAudio = true)

    override suspend fun prepareRestorePlaylist(name: String): MStreamRestoreResult =
        restorePlaylistInternal(name, downloadAudio = false)

    private suspend fun restorePlaylistInternal(
        name: String,
        downloadAudio: Boolean,
    ): MStreamRestoreResult = withContext(ioDispatcher) {
        val config = requireConfig()
        val remote = remoteFactory(config)
        val entries = remote.loadPlaylist(name)
        val sidecar = loadPlaylistSidecar(remote, config, name)
        val sidecarPlaylist = sidecar?.playlist
        val linked = playlistDao.getByMstreamPlaylistName(name)
            ?: playlistDao.getByMstreamPlaylistId(name)
        val existing = linked ?: findMergeTarget(name, sidecarPlaylist)

        val playlistId: String
        val songs: List<SongEntity>
        val alreadyInLibrary = existing != null
        if (existing == null) {
            val id = newId()
            val restoredSongs = buildRestoredSongs(
                playlistId = id,
                entries = entries,
                startPosition = 0,
                sidecarSongs = sidecar?.songs.orEmpty(),
            )
            val restoredName = sidecarPlaylist?.name?.takeIf { it.isNotBlank() } ?: name
            val restoredSource = sidecarPlaylist?.sourceId?.takeIf { it.isNotBlank() }
            val restoredOrigin = if (restoredSource != null) {
                PlaylistOrigin.fromWire(sidecarPlaylist?.origin)
            } else {
                PlaylistOrigin.MSTREAM
            }
            val playlist = PlaylistEntity(
                id = id,
                spotifyId = restoredSource ?: name,
                name = restoredName,
                owner = sidecarPlaylist?.owner ?: "mStream",
                coverUrl = sidecarPlaylist?.coverUrl,
                trackCount = restoredSongs.size,
                status = PlaylistStatus.NEW,
                createdAt = sidecarPlaylist?.createdAt ?: now(),
                lastSyncedAt = sidecarPlaylist?.lastSyncedAt,
                sortOrder = sidecarPlaylist?.sortOrder ?: 0,
                origin = restoredOrigin,
                sortField = sidecarPlaylist?.sortField
                    ?: PlaylistEntity.SORT_FIELD_PLAYLIST_ORDER,
                sortDescending = sidecarPlaylist?.sortDescending ?: false,
                mstreamPlaylistName = name,
            )
            transactions.withinTransaction {
                playlistDao.insert(playlist)
                if (restoredSongs.isNotEmpty()) songDao.insertAll(restoredSongs)
            }
            playlistId = id
            songs = restoredSongs
        } else {
            val existingSongs = songDao.getSongsForPlaylist(existing.id)
            val visibleExistingCount = existingSongs.count { !it.isUnavailablePlaceholder() }
            val knownPaths = existingSongs.mapNotNull { it.mstreamFilepath }.toSet()
            val newSongs = buildRestoredSongs(
                playlistId = existing.id,
                entries = entries.filter { it.filepath !in knownPaths },
                startPosition = existingSongs.size,
                sidecarSongs = sidecar?.songs.orEmpty(),
            )
            if (newSongs.isNotEmpty()) {
                transactions.withinTransaction {
                    songDao.insertAll(newSongs)
                    val restoredSource = sidecarPlaylist?.sourceId?.takeIf { it.isNotBlank() }
                    playlistDao.update(
                        existing.copy(
                            trackCount = visibleExistingCount + newSongs.size,
                            owner = existing.owner ?: sidecarPlaylist?.owner,
                            coverUrl = existing.coverUrl ?: sidecarPlaylist?.coverUrl,
                            origin = if (existing.origin == PlaylistOrigin.MSTREAM && restoredSource != null) {
                                PlaylistOrigin.fromWire(sidecarPlaylist?.origin)
                            } else {
                                existing.origin
                            },
                            spotifyId = if (existing.origin == PlaylistOrigin.MSTREAM && restoredSource != null) {
                                restoredSource
                            } else {
                                existing.spotifyId
                            },
                            mstreamPlaylistName = existing.mstreamPlaylistName ?: name,
                        ),
                    )
                }
            }
            playlistId = existing.id
            songs = existingSongs + newSongs
        }

        var downloaded = 0
        var failed = 0
        if (downloadAudio) for (song in songs) {
            val serverPath = song.mstreamFilepath?.takeIf { it.isNotBlank() } ?: continue
            val localFile = song.filePath?.let(::File)
            if (song.status == SongStatus.DOWNLOADED && localFile != null && localFile.isFile) continue
            val destination = musicStore.resolveOutputPath(song.artists, song.title)
            try {
                destination.parentFile?.mkdirs()
                remote.downloadAudio(serverPath, destination)
                songDao.update(
                    song.copy(
                        status = SongStatus.DOWNLOADED,
                        filePath = destination.absolutePath,
                        fileSize = destination.length(),
                        downloadedAt = now(),
                        error = null,
                    ),
                )
                downloaded++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = (e as? MStreamException)?.userMessage()
                    ?: e.message
                    ?: "Download failed."
                songDao.update(song.copy(status = SongStatus.FAILED, error = message))
                failed++
            }
        }
        return@withContext MStreamRestoreResult(
            playlistId = playlistId,
            playlistName = name,
            alreadyInLibrary = alreadyInLibrary,
            totalTracks = songs.size,
            downloadedTracks = downloaded,
            failedTracks = failed,
        )
    }

    /** Reads the current settings + stored secret; null when required fields are missing. */
    suspend fun loadConfig(): MStreamConfig? {
        val url = settings.getMStreamUrl().trim()
        val username = settings.getMStreamUsername().trim()
        val credential = credentialStore.readCredential().orEmpty()
        if (url.isBlank() || username.isBlank() || credential.isBlank()) return null
        return MStreamConfig(
            baseUrl = url,
            username = username,
            credential = credential,
            library = settings.getMStreamLibrary().trim(),
            enabled = settings.getMStreamEnabled(),
        )
    }

    private suspend fun requireConfig(): MStreamConfig =
        loadConfig() ?: throw MStreamException(
            MStreamErrorKind.NOT_CONFIGURED,
            "Configure the mStream server URL, username, and password in Settings.",
        )

    private data class PendingProbe(
        val filePath: String,
        val fingerprint: MStreamTrackFingerprint,
        val file: File,
    )

    private suspend fun syncPlaylistWith(
        config: MStreamConfig,
        remote: MStreamRemote,
        playlistId: String,
        knownVpaths: List<String>? = null,
    ): MStreamSyncOutcome {
        val playlist = playlistDao.getById(playlistId)
            ?: return MStreamSyncOutcome.Failed("Playlist not found.")
        val library = resolveLibrary(config, remote, knownVpaths)
        val targetName = playlist.name.trim().ifBlank { playlist.spotifyId }
        val playlistFolder = playlistFolderName(playlist)
        val virtualDirectory = "/" + library + "/Ghostify/" + playlistFolder
        val desiredPrefix = library + "/Ghostify/" + playlistFolder + "/"
        val songs = songDao.getSongsForPlaylist(playlistId)
            .filterNot { it.isUnavailablePlaceholder() }
        val serverPaths = ArrayList<String>(songs.size)
        val resolvedPaths = LinkedHashMap<String, String>()
        val changedDbPaths = ArrayList<Pair<String, String>>()
        val fingerprints = HashMap<String, MStreamTrackFingerprint>()
        var uploaded = 0

        try {
            val previousSidecar = loadPlaylistSidecarAt(remote, library, playlistFolder)
            val previousSongs = previousSidecar?.songs.orEmpty().entries.associate { (path, song) ->
                normalizeServerPath(path) to song
            }
            val uploads = ArrayList<File>()
            val legacyProbes = ArrayList<PendingProbe>()
            for (song in songs) {
                val existingRaw = song.mstreamFilepath?.takeIf { it.isNotBlank() }
                val existingPath = existingRaw?.let(::normalizeServerPath)
                val existingInFolder = existingPath != null &&
                    existingPath.startsWith(desiredPrefix)
                val localFile = song.filePath?.takeIf { it.isNotBlank() }?.let(::File)
                val localUsable = song.status == SongStatus.DOWNLOADED &&
                    localFile != null && localFile.isFile
                val candidatePath = when {
                    existingInFolder -> existingPath
                    localUsable -> desiredPrefix + localFile!!.name
                    else -> existingPath
                } ?: continue

                if (localUsable && localFile != null && candidatePath.startsWith(desiredPrefix)) {
                    val prior = previousSongs[candidatePath]
                    val fingerprint = fingerprintFor(localFile, prior)
                    fingerprints[song.id] = fingerprint
                    val priorMatches = prior != null &&
                        prior.sha256 != null &&
                        prior.fileSize == fingerprint.fileSize &&
                        prior.sha256 == fingerprint.sha256
                    when {
                        // Manifest already confirms this exact local file was
                        // uploaded: trust it instead of spending a HEAD request
                        // per track on every sync.
                        priorMatches -> Unit
                        // Brand-new track with no manifest entry cannot exist on
                        // the server yet.
                        !existingInFolder && prior == null -> uploads.add(localFile)
                        // Legacy rows without a fingerprint need one probe to
                        // decide whether the server already has the file.
                        prior?.sha256 == null -> legacyProbes.add(
                            PendingProbe(candidatePath, fingerprint, localFile),
                        )
                        // Local content changed since the last sync.
                        else -> uploads.add(localFile)
                    }
                } else {
                    previousSongs[candidatePath]?.toFingerprint()?.let { fingerprints[song.id] = it }
                }

                resolvedPaths[song.id] = candidatePath
                serverPaths.add(candidatePath)
                if (existingRaw != candidatePath) changedDbPaths.add(song.id to candidatePath)
            }

            if (legacyProbes.isNotEmpty()) {
                val probeResults = coroutineScope {
                    val semaphore = Semaphore(MAX_PROBE_CONCURRENCY)
                    legacyProbes
                        .map { it.filePath }
                        .distinct()
                        .map { path ->
                            async {
                                semaphore.withPermit {
                                    path to probeServerFile(remote, path)
                                }
                            }
                        }
                        .awaitAll()
                        .toMap()
                }
                for (probe in legacyProbes) {
                    val result = probeResults[probe.filePath]
                    val serverState = when {
                        result == null -> ServerFileState.Unknown
                        !result.exists -> ServerFileState.Missing
                        result.size != null && result.size != probe.fingerprint.fileSize ->
                            ServerFileState.SizeMismatch
                        else -> ServerFileState.Present
                    }
                    val canSkip = serverState == ServerFileState.Present ||
                        serverState == ServerFileState.Unknown
                    if (!canSkip) uploads.add(probe.file)
                }
            }
            for (file in uploads) {
                remote.uploadAudio(file, virtualDirectory)
                uploaded++
            }

            val oldName = playlist.mstreamPlaylistName?.takeIf { it.isNotBlank() }
            if (oldName != null && oldName != targetName) {
                try {
                    remote.renamePlaylist(oldName, targetName)
                } catch (e: MStreamException) {
                    if (e.kind == MStreamErrorKind.UNAUTHORIZED) throw e
                    Timber.w(e, "MStreamSyncManager: rename failed, saving target playlist instead")
                }
            }
            val uniquePaths = serverPaths.distinct()
            val sidecar = MStreamPlaylistSidecar.encode(
                playlist = playlist.copy(
                    mstreamPlaylistName = targetName,
                    lastSyncedAt = playlist.lastSyncedAt ?: now(),
                ),
                songs = songs,
                pathOverrides = resolvedPaths,
                fingerprints = fingerprints,
            )
            val sidecarFile = createSidecarTempFile()
            try {
                sidecarFile.writeText(sidecar)
                remote.uploadAudio(sidecarFile, virtualDirectory)
            } finally {
                sidecarFile.delete()
                sidecarFile.parentFile?.delete()
            }
            remote.savePlaylist(targetName, uniquePaths)
            playlistDao.setMstreamPlaylistName(playlistId, targetName)
            for ((songId, path) in changedDbPaths) {
                songDao.updateMstreamFilepath(songId, path)
            }
            return MStreamSyncOutcome.Success(
                serverPlaylistName = targetName,
                uploadedTracks = uploaded,
                savedTracks = uniquePaths.size,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: MStreamException) {
            return MStreamSyncOutcome.Failed(e.userMessage())
        }
    }

    /**
     * Probe failures other than connectivity/auth are treated as "unknown" so
     * servers that do not support HEAD still skip via the manifest fallback.
     */
    private suspend fun probeServerFile(
        remote: MStreamRemote,
        filepath: String,
    ): MStreamRemoteFile? = try {
        remote.probeAudio(filepath)
    } catch (e: CancellationException) {
        throw e
    } catch (e: MStreamException) {
        if (e.kind == MStreamErrorKind.NETWORK || e.kind == MStreamErrorKind.UNAUTHORIZED) {
            throw e
        }
        null
    } catch (_: Exception) {
        null
    }

    private enum class ServerFileState {
        Present,
        Missing,
        SizeMismatch,
        Unknown,
    }

    private fun normalizeServerPath(path: String): String =
        path.trim().replace('\\', '/').replace(Regex("/+"), "/").trimStart('/')

    /**
     * Reuses the manifest's SHA-256 when the local file's size and mtime are
     * unchanged, so syncing a multi-GB playlist does not re-read every track.
     * Any local modification triggers a fresh hash and re-upload comparison.
     */
    private fun fingerprintFor(
        file: File,
        prior: MStreamSidecarSong?,
    ): MStreamTrackFingerprint {
        val size = file.length()
        val modified = file.lastModified()
        val priorHash = prior?.sha256
        if (priorHash != null && prior?.fileSize == size && prior.fileModifiedAt == modified) {
            return MStreamTrackFingerprint(size, priorHash, modified)
        }
        return MStreamTrackFingerprint(size, sha256(file), modified)
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private suspend fun resolveLibrary(
        config: MStreamConfig,
        remote: MStreamRemote,
        knownVpaths: List<String>?,
    ): String {
        val configured = config.library.trim().trim('/')
        if (configured.isNotEmpty()) return configured
        val vpaths = knownVpaths ?: remote.authenticate().vpaths
        return vpaths.firstOrNull { it.isNotBlank() }?.trim('/') ?: "Music"
    }

    /**
     * Folder name for one playlist beneath `Ghostify/`.
     *
     * Keeps playlists apart on the server while staying inside a single
     * virtual path segment: separators and characters that are invalid on
     * common filesystems become underscores, and the length is bounded.
     */
    private fun playlistFolderName(playlist: PlaylistEntity): String =
        playlistFolderName(playlist.name, playlist.spotifyId)

    private fun playlistFolderName(name: String, fallback: String): String {
        val raw = name.trim().ifBlank { fallback }
        val safe = raw
            .replace(Regex("""[\\/:*?"<>|]"""), "_")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trim('.')
            .take(MAX_PLAYLIST_FOLDER_LENGTH)
            .trim()
        return safe.ifBlank { "Playlist" }
    }

    /**
     * Reads the opaque metadata sidecar written next to a playlist's audio.
     * Missing or unreadable sidecars are non-fatal: the playlist still restores
     * from mStream's own entries.
     */
    private suspend fun loadPlaylistSidecar(
        remote: MStreamRemote,
        config: MStreamConfig,
        name: String,
    ): MStreamSidecar? {
        val library = try {
            resolveLibrary(config, remote, null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return loadPlaylistSidecarAt(remote, library, playlistFolderName(name, name))
    }

    private suspend fun loadPlaylistSidecarAt(
        remote: MStreamRemote,
        library: String,
        playlistFolder: String,
    ): MStreamSidecar? {
        val folder = "$library/Ghostify/$playlistFolder"
        val temp = try {
            createSidecarTempFile()
        } catch (_: Exception) {
            return null
        }
        return try {
            remote.downloadAudio("$folder/${MStreamPlaylistSidecar.FILE_NAME}", temp)
            MStreamPlaylistSidecar.decode(temp.readText())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            temp.delete()
            temp.parentFile?.delete()
        }
    }

    private fun createSidecarTempFile(): File {
        val root = musicStore.rootDir
        root.mkdirs()
        val dir = File(root, "ghostify-sidecar-${UUID.randomUUID()}")
        dir.mkdirs()
        return File(dir, MStreamPlaylistSidecar.FILE_NAME)
    }

    /**
     * Finds an existing local playlist that is the same original playlist as the
     * sidecar describes, so a restore merges instead of creating a duplicate.
     */
    private suspend fun findMergeTarget(
        serverName: String,
        sidecar: MStreamSidecarPlaylist?,
    ): PlaylistEntity? {
        val name = sidecar?.name?.takeIf { it.isNotBlank() } ?: return null
        val sourceId = sidecar.sourceId?.takeIf { it.isNotBlank() } ?: return null
        val origin = PlaylistOrigin.fromWire(sidecar.origin)
        val owner = sidecar.owner.orEmpty()
        return playlistDao.observeAll().first().firstOrNull { local ->
            local.name == name &&
                local.origin == origin &&
                local.spotifyId == sourceId &&
                local.owner.orEmpty() == owner &&
                (local.mstreamPlaylistName.isNullOrBlank() || local.mstreamPlaylistName == serverName)
        }
    }

    private fun buildRestoredSongs(
        playlistId: String,
        entries: List<MStreamPlaylistEntry>,
        startPosition: Int,
        sidecarSongs: Map<String, MStreamSidecarSong>,
    ): List<SongEntity> {
        val unique = entries
            .filter { it.filepath.isNotBlank() }
            .distinctBy { it.filepath }
        return unique.mapIndexed { index, entry ->
            val meta = sidecarSongs[entry.filepath]
            SongEntity(
                id = newId(),
                playlistId = playlistId,
                spotifyId = meta?.spotifyId?.takeIf { it.isNotBlank() }
                    ?: ("mstream:" + entry.filepath),
                title = meta?.title ?: entry.title,
                artists = meta?.artists ?: entry.artists,
                album = meta?.album ?: entry.album,
                durationMs = meta?.durationMs?.takeIf { it > 0 } ?: entry.durationMs,
                coverUrl = meta?.coverUrl,
                lyrics = meta?.lyrics,
                lyricsSource = meta?.lyricsSource,
                lyricsEdited = meta?.lyricsEdited ?: false,
                metadataEdited = meta?.metadataEdited ?: false,
                ytId = meta?.ytId,
                ytUrl = meta?.ytUrl,
                ytName = meta?.ytName,
                ytChannel = meta?.ytChannel,
                bitrate = meta?.bitrate ?: entry.bitrate,
                status = SongStatus.PENDING,
                position = startPosition + index,
                addedAt = meta?.addedAt ?: System.currentTimeMillis(),
                mstreamFilepath = entry.filepath,
            )
        }.filterNot { it.isUnavailablePlaceholder() }
    }
    private companion object {
        const val MAX_PLAYLIST_FOLDER_LENGTH = 80
        const val MAX_PROBE_CONCURRENCY = 8
    }
}
