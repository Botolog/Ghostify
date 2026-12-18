package xyz.botolog.ghostify.download.data

import xyz.botolog.ghostify.data.db.dao.PlaylistDao
import xyz.botolog.ghostify.data.db.dao.SongDao
import xyz.botolog.ghostify.data.db.dao.SongDownloadRow
import xyz.botolog.ghostify.data.db.entity.SongEntity
import xyz.botolog.ghostify.data.model.PlaylistStatus as CanonicalPlaylistStatus
import xyz.botolog.ghostify.data.model.SongStatus as CanonicalSongStatus
import xyz.botolog.ghostify.download.DownloadRepository
import xyz.botolog.ghostify.download.DownloadStatus
import xyz.botolog.ghostify.download.PlaylistRecord
import xyz.botolog.ghostify.download.PlaylistStatus
import xyz.botolog.ghostify.download.SongRecord
import xyz.botolog.ghostify.download.SongStateMachine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import timber.log.Timber

/**
 * Room-backed implementation of [DownloadRepository] over the canonical `data/`
 * database. Status transitions are validated through the state machine so an
 * illegal write surfaces as an [xyz.botolog.ghostify.download.IllegalStateTransition]
 * instead of silently corrupting the database (T-044).
 */
class RoomDownloadRepository(
    private val songDao: SongDao,
    private val playlistDao: PlaylistDao,
) : DownloadRepository {

    /**
     * Returns all songs for a playlist, mapped to [SongRecord] domain objects.
     *
     * @param playlistId the playlist to query.
     */
    override suspend fun songsFor(playlistId: String): List<SongRecord> {
        Timber.i("RoomDownloadRepository.songsFor: START")
        val result = songDao.getDownloadRowsForPlaylist(playlistId)
            .map { it.toRecord() }
            .filterNot { it.isUnavailablePlaceholder }
        Timber.i("RoomDownloadRepository.songsFor: returning ${result.size} songs")
        return result
    }

    /**
     * Returns a live flow of songs for a playlist, mapped to [SongRecord] domain objects.
     *
     * Uses the lyrics-free projection so progress emissions never load the large
     * `lyrics` column for the whole playlist.
     *
     * @param playlistId the playlist to observe.
     */
    override fun observeSongs(playlistId: String): Flow<List<SongRecord>> {
        Timber.i("RoomDownloadRepository.observeSongs: START")
        val flow = songDao.observeDownloadRowsForPlaylist(playlistId).map { list ->
            list.map { it.toRecord() }.filterNot { it.isUnavailablePlaceholder }
        }
        Timber.i("RoomDownloadRepository.observeSongs: returning flow")
        return flow
    }

    /**
     * Returns a single song by ID, or `null` if not found.
     *
     * @param songId the song to retrieve.
     */
    override suspend fun getSong(songId: String): SongRecord? {
        Timber.i("RoomDownloadRepository.getSong: START")
        val result = songDao.getById(songId)?.toRecord()?.takeUnless { it.isUnavailablePlaceholder }
        Timber.i("RoomDownloadRepository.getSong: returning $result")
        return result
    }

    /**
     * Applies a status transition to a single song after validating it through
     * [SongStateMachine].
     *
     * @param songId the song to update.
     * @param status the target status.
     * @param filePath optional file path to set.
     * @param error optional error message to set.
     */
    override suspend fun setStatus(
        songId: String,
        status: DownloadStatus,
        filePath: String?,
        error: String?,
        lyrics: String?,
    ) {
        Timber.i("RoomDownloadRepository.setStatus: START")
        val current = songDao.getById(songId)
        if (current != null) {
            SongStateMachine.requireTransition(current.status.toDownloadStatus(), status)
        }
        songDao.setStatus(songId, status.toSongStatus(), filePath, error)
        if (lyrics != null) {
            songDao.updateLyrics(songId, lyrics)
        }
        Timber.d("RoomDownloadRepository: song $songId state changed to $status")
    }

    /**
     * Bulk-updates the status of multiple songs without transition validation.
     *
     * Ids are written in chunks (<= [xyz.botolog.ghostify.data.db.dao.SongDao.UPDATE_STATUS_CHUNK_SIZE])
     * inside a single transaction so a whole-playlist selection never exceeds
     * SQLite's `IN (...)` variable limit.
     *
     * @param songIds the songs to update.
     * @param status the target status.
     */
    override suspend fun setStatuses(
        songIds: Collection<String>,
        status: DownloadStatus,
    ) {
        Timber.i("RoomDownloadRepository.setStatuses: START")
        songDao.updateStatusChunked(songIds.toList(), status.toSongStatus())
        Timber.d("RoomDownloadRepository: ${songIds.size} songs state changed to $status")
    }

    /**
     * Returns the playlist-level status, or `null` if the playlist is unknown.
     *
     * @param playlistId the playlist to query.
     */
    override suspend fun getPlaylistStatus(playlistId: String): PlaylistStatus? {
        Timber.i("RoomDownloadRepository.getPlaylistStatus: START")
        val result = playlistDao.getPlaylistStatus(playlistId)?.toPlaylistStatus()
        Timber.i("RoomDownloadRepository.getPlaylistStatus: returning $result")
        return result
    }

    override suspend fun getPlaylist(playlistId: String): PlaylistRecord? {
        Timber.i("RoomDownloadRepository.getPlaylist: START")
        val entity = playlistDao.getById(playlistId) ?: return null
        val result = PlaylistRecord(
            id = entity.id,
            status = entity.status.toPlaylistStatus(),
            coverUrl = entity.coverUrl,
            coverArtLocalPath = entity.coverArtLocalPath,
        )
        Timber.i("RoomDownloadRepository.getPlaylist: returning $result")
        return result
    }

    /**
     * Sets the playlist-level status.
     *
     * @param playlistId the playlist to update.
     * @param status the target status.
     */
    override suspend fun setPlaylistStatus(playlistId: String, status: PlaylistStatus) {
        Timber.i("RoomDownloadRepository.setPlaylistStatus: START")
        playlistDao.setPlaylistStatus(playlistId, status.toCanonicalStatus())
        Timber.d("RoomDownloadRepository: playlist $playlistId state changed to $status")
    }

    /**
     * Returns all known playlist IDs.
     */
    override suspend fun allPlaylistIds(): List<String> {
        Timber.i("RoomDownloadRepository.allPlaylistIds: START")
        val result = playlistDao.allPlaylistIds()
        Timber.i("RoomDownloadRepository.allPlaylistIds: returning ${result.size} ids")
        return result
    }

    override suspend fun updateLyrics(songId: String, lyrics: String?) {
        songDao.updateLyrics(songId, lyrics)
    }

    override suspend fun updateYoutubeMeta(songId: String, ytUrl: String?, ytName: String?, ytChannel: String?) {
        songDao.updateYoutubeMeta(songId, ytUrl, ytName, ytChannel)
    }

    override suspend fun updateDownloadMeta(songId: String, bitrate: Int?, fileSize: Long?, downloadedAt: Long?) {
        songDao.updateDownloadMeta(songId, bitrate, fileSize, downloadedAt)
    }

    override suspend fun updateLyricsSource(songId: String, source: String?) {
        songDao.updateLyricsSource(songId, source)
    }

    override suspend fun updateLyricsEdited(songId: String, edited: Boolean) {
        songDao.updateLyricsEdited(songId, edited)
    }

    override suspend fun updateCoverArtLocalPath(songId: String, path: String?) {
        songDao.updateCoverArtLocalPath(songId, path)
    }

    override suspend fun updatePlaylistCoverArtLocalPath(playlistId: String, path: String?) {
        playlistDao.updateCoverArtLocalPath(playlistId, path)
    }

    internal fun SongDownloadRow.toRecord(): SongRecord = SongRecord(
        id = id,
        playlistId = playlistId,
        spotifyId = spotifyId,
        title = title,
        artists = artists,
        position = position,
        status = status.toDownloadStatus(),
        filePath = filePath,
        error = error,
        ytId = ytId,
        album = album,
        durationMs = durationMs.toLong(),
        coverUrl = coverUrl,
        coverArtLocalPath = coverArtLocalPath,
        bitrate = bitrate,
        mstreamFilepath = mstreamFilepath,
    )

    internal fun SongEntity.toRecord(): SongRecord = SongRecord(
        id = id,
        playlistId = playlistId,
        spotifyId = spotifyId,
        title = title,
        artists = artists,
        position = position,
        status = status.toDownloadStatus(),
        filePath = filePath,
        error = error,
        ytId = ytId,
        album = album,
        durationMs = durationMs.toLong(),
        coverUrl = coverUrl,
        coverArtLocalPath = coverArtLocalPath,
        bitrate = bitrate,
        mstreamFilepath = mstreamFilepath,
    )
}

/** Canonical `songs.status` -> download-manager `DownloadStatus`. */
private fun CanonicalSongStatus.toDownloadStatus(): DownloadStatus = when (this) {
    CanonicalSongStatus.PENDING -> DownloadStatus.PENDING
    CanonicalSongStatus.QUEUED -> DownloadStatus.QUEUED
    CanonicalSongStatus.DOWNLOADING -> DownloadStatus.DOWNLOADING
    CanonicalSongStatus.DOWNLOADED -> DownloadStatus.DOWNLOADED
    CanonicalSongStatus.FAILED -> DownloadStatus.FAILED
    CanonicalSongStatus.CANCELED -> DownloadStatus.CANCELED
    // REMOVED rows are deleted by the sync layer before the download manager ever
    // sees them; if one slips through it behaves like a cancelled, terminal track.
    CanonicalSongStatus.REMOVED -> DownloadStatus.CANCELED
}

/** Download-manager `DownloadStatus` -> canonical `songs.status`. */
private fun DownloadStatus.toSongStatus(): CanonicalSongStatus = when (this) {
    DownloadStatus.PENDING -> CanonicalSongStatus.PENDING
    DownloadStatus.QUEUED -> CanonicalSongStatus.QUEUED
    DownloadStatus.DOWNLOADING -> CanonicalSongStatus.DOWNLOADING
    DownloadStatus.DOWNLOADED -> CanonicalSongStatus.DOWNLOADED
    DownloadStatus.FAILED -> CanonicalSongStatus.FAILED
    DownloadStatus.CANCELED -> CanonicalSongStatus.CANCELED
}

/** Canonical playlist status -> download-manager [PlaylistStatus]. */
private fun CanonicalPlaylistStatus.toPlaylistStatus(): PlaylistStatus =
    PlaylistStatus.valueOf(name)

/** Download-manager [PlaylistStatus] -> canonical playlist status. */
private fun PlaylistStatus.toCanonicalStatus(): CanonicalPlaylistStatus =
    CanonicalPlaylistStatus.valueOf(name)
