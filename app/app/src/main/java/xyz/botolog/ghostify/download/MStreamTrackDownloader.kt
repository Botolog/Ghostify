package xyz.botolog.ghostify.download

import kotlinx.coroutines.CancellationException
import timber.log.Timber
import xyz.botolog.ghostify.data.repo.SettingsRepository
import xyz.botolog.ghostify.file.MusicStore
import xyz.botolog.ghostify.mstream.MStreamClient
import xyz.botolog.ghostify.mstream.MStreamConfig
import xyz.botolog.ghostify.mstream.MStreamCredentialStore
import xyz.botolog.ghostify.mstream.MStreamErrorKind
import xyz.botolog.ghostify.mstream.MStreamException
import xyz.botolog.ghostify.mstream.MStreamRemote

/**
 * Downloads a restored mStream track from `/media/...` while reporting progress
 * through the regular download queue. This is what lets a restored playlist use
 * the same per-track progress, retry and cancel machinery as a YouTube download.
 */
class MStreamTrackDownloader(
    private val settings: SettingsRepository,
    private val credentialStore: MStreamCredentialStore,
    private val musicStore: MusicStore,
    private val clientFactory: (MStreamConfig) -> MStreamRemote = { config ->
        MStreamClient(config.baseUrl, config.username, config.credential)
    },
) : TrackDownloader {

    private val remoteLock = Any()
    @Volatile
    private var cachedConfig: MStreamConfig? = null
    @Volatile
    private var cachedRemote: MStreamRemote? = null

    private fun remoteFor(config: MStreamConfig): MStreamRemote {
        val existingConfig = cachedConfig
        val existingRemote = cachedRemote
        if (existingConfig == config && existingRemote != null) return existingRemote
        synchronized(remoteLock) {
            val currentConfig = cachedConfig
            val currentRemote = cachedRemote
            if (currentConfig == config && currentRemote != null) return currentRemote
            val created = clientFactory(config)
            cachedConfig = config
            cachedRemote = created
            return created
        }
    }

    override suspend fun download(song: SongRecord, onProgress: (Float) -> Unit): TrackDownloadResult {
        val filepath = song.mstreamFilepath?.takeIf { it.isNotBlank() }
            ?: return TrackDownloadResult(
                songId = song.id,
                error = DownloadError.Generic("No mStream file path for this track"),
            )
        val baseUrl = settings.getMStreamUrl().trim()
        val username = settings.getMStreamUsername().trim()
        val credential = credentialStore.readCredential().orEmpty()
        if (baseUrl.isBlank() || username.isBlank() || credential.isBlank()) {
            return TrackDownloadResult(
                songId = song.id,
                error = DownloadError.NotFound("mStream is not configured"),
            )
        }
        val destination = musicStore.resolveOutputPath(song.artists, song.title)
        return try {
            destination.parentFile?.mkdirs()
            val config = MStreamConfig(
                baseUrl = baseUrl,
                username = username,
                credential = credential,
                library = "",
                enabled = true,
            )
            remoteFor(config).downloadAudioWithProgress(filepath, destination, onProgress)
            TrackDownloadResult(
                songId = song.id,
                filePath = destination.absolutePath,
                fileSize = destination.length(),
                bitrate = song.bitrate?.toString(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: MStreamException) {
            Timber.w(e, "MStreamTrackDownloader: download FAILED for ${song.id}")
            TrackDownloadResult(
                songId = song.id,
                error = when (e.kind) {
                    MStreamErrorKind.NOT_FOUND -> DownloadError.NotFound(e.userMessage())
                    MStreamErrorKind.NETWORK -> DownloadError.Network(e.userMessage())
                    else -> DownloadError.Generic(e.userMessage())
                },
            )
        } catch (e: Exception) {
            Timber.w(e, "MStreamTrackDownloader: download FAILED for ${song.id}")
            TrackDownloadResult(
                songId = song.id,
                error = DownloadError.Generic(e.message ?: "mStream download failed"),
            )
        }
    }

    override suspend fun cancel(songId: String) {
        // The HTTP stream is bounded by the connection read timeout; the queue's
        // cancellation still stops processing subsequent tracks.
    }
}

/**
 * Routes restored mStream tracks to [mstream] and everything else to [primary].
 */
class SourceAwareTrackDownloader(
    private val primary: TrackDownloader,
    private val mstream: TrackDownloader,
) : TrackDownloader {

    override suspend fun download(song: SongRecord, onProgress: (Float) -> Unit): TrackDownloadResult =
        if (!song.mstreamFilepath.isNullOrBlank()) {
            mstream.download(song, onProgress)
        } else {
            primary.download(song, onProgress)
        }

    override suspend fun cancel(songId: String) {
        primary.cancel(songId)
        mstream.cancel(songId)
    }
}
