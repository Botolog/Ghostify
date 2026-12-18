package xyz.botolog.ghostify.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceAwareTrackDownloaderTest {

    private class RecordingDownloader(
        private val handler: suspend (SongRecord, (Float) -> Unit) -> TrackDownloadResult,
    ) : TrackDownloader {
        val calls = ArrayList<SongRecord>()

        override suspend fun download(song: SongRecord, onProgress: (Float) -> Unit): TrackDownloadResult {
            calls += song
            return handler(song, onProgress)
        }

        override suspend fun cancel(songId: String) = Unit
    }

    private fun song(
        mstreamFilepath: String? = "Music/Ghostify/Road/one.mp3",
        spotifyId: String = "spotify123",
        ytId: String? = null,
    ) = SongRecord(
        id = "s1",
        playlistId = "p1",
        spotifyId = spotifyId,
        title = "One",
        artists = "Artist",
        position = 0,
        status = DownloadStatus.FAILED,
        ytId = ytId,
        mstreamFilepath = mstreamFilepath,
    )

    @Test
    fun mStreamSuccessNeverCallsPrimary() = runTest {
        val primary = RecordingDownloader { _, _ -> error("primary should not run") }
        val mstream = RecordingDownloader { s, _ ->
            TrackDownloadResult(songId = s.id, filePath = "/music/one.mp3")
        }
        val downloader = SourceAwareTrackDownloader(primary, mstream)

        val result = downloader.download(song()) { }

        assertTrue(result.isSuccess)
        assertEquals(1, mstream.calls.size)
        assertTrue(primary.calls.isEmpty())
    }

    @Test
    fun mStreamFailureFallsBackToOriginalSource() = runTest {
        val primary = RecordingDownloader { s, onProgress ->
            onProgress(0.5f)
            TrackDownloadResult(
                songId = s.id,
                filePath = "/music/from-source.mp3",
                bitrate = "320",
                ytUrl = "https://youtube.example/one",
            )
        }
        val mstream = RecordingDownloader { s, _ ->
            TrackDownloadResult(
                songId = s.id,
                error = DownloadError.NotFound("mStream returned 404"),
            )
        }
        val downloader = SourceAwareTrackDownloader(primary, mstream)
        val progress = ArrayList<Float>()

        val result = downloader.download(song(ytId = "yt-1", spotifyId = "yt-1")) { progress += it }

        assertTrue(result.isSuccess)
        assertEquals("/music/from-source.mp3", result.filePath)
        assertEquals("320", result.bitrate)
        assertEquals(1, mstream.calls.size)
        assertEquals(1, primary.calls.size)
        assertEquals("https://www.youtube.com/watch?v=yt-1", primary.calls.single().sourceUrl)
        assertEquals(0f, progress.first())
    }

    @Test
    fun tracksWithoutMStreamPathGoStraightToPrimary() = runTest {
        val primary = RecordingDownloader { s, _ ->
            TrackDownloadResult(songId = s.id, filePath = "/music/primary.mp3")
        }
        val mstream = RecordingDownloader { _, _ -> error("mstream should not run") }
        val downloader = SourceAwareTrackDownloader(primary, mstream)

        val result = downloader.download(song(mstreamFilepath = null)) { }

        assertTrue(result.isSuccess)
        assertEquals(1, primary.calls.size)
        assertTrue(mstream.calls.isEmpty())
    }

    @Test
    fun primaryFailureResultIsReturnedWhenBothSourcesFail() = runTest {
        val primary = RecordingDownloader { s, _ ->
            TrackDownloadResult(songId = s.id, error = DownloadError.Generic("source failed too"))
        }
        val mstream = RecordingDownloader { s, _ ->
            TrackDownloadResult(songId = s.id, error = DownloadError.NotFound("missing on server"))
        }
        val downloader = SourceAwareTrackDownloader(primary, mstream)

        val result = downloader.download(song()) { }

        assertFalse(result.isSuccess)
        assertEquals("source failed too", result.error?.message)
    }

    @Test
    fun canceledMStreamDownloadDoesNotFallBack() = runTest {
        val primary = RecordingDownloader { _, _ -> error("primary should not run") }
        val mstream = RecordingDownloader { s, _ ->
            TrackDownloadResult(songId = s.id, error = DownloadError.Canceled)
        }
        val downloader = SourceAwareTrackDownloader(primary, mstream)

        val result = downloader.download(song()) { }

        assertEquals(DownloadError.Canceled, result.error)
        assertTrue(primary.calls.isEmpty())
    }

    @Test
    fun cancellationExceptionPropagatesWithoutFallback() = runTest {
        val primary = RecordingDownloader { _, _ -> error("primary should not run") }
        val mstream = RecordingDownloader { _, _ -> throw CancellationException("cancelled") }
        val downloader = SourceAwareTrackDownloader(primary, mstream)

        var cancelled = false
        try {
            downloader.download(song()) { }
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
        assertTrue(primary.calls.isEmpty())
    }
}
