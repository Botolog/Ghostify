package xyz.botolog.ghostify.mstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import xyz.botolog.ghostify.data.db.entity.PlaylistEntity
import xyz.botolog.ghostify.data.db.entity.SongEntity

class MStreamPlaylistSidecarTest {

    @Test
    fun encodeDecodePreservesPlaylistDetailsAndSongMetadata() {
        val playlist = PlaylistEntity(
            id = "p1",
            spotifyId = "yt",
            name = "Road",
            owner = "Owner",
            coverUrl = "https://cover",
            trackCount = 1,
            createdAt = 123,
            lastSyncedAt = 456,
            sortOrder = 7,
            sortField = "title",
            sortDescending = true,
            mstreamPlaylistName = "Road",
        )
        val song = SongEntity(
            id = "s1",
            playlistId = "p1",
            spotifyId = "yt-1",
            title = "Title",
            artists = "Artist",
            album = "Album",
            durationMs = 1000,
            coverUrl = "https://track-cover",
            lyrics = "la la",
            lyricsSource = "user",
            lyricsEdited = true,
            metadataEdited = true,
            ytId = "yt-1",
            ytUrl = "https://youtube/1",
            ytName = "YT name",
            ytChannel = "YT channel",
            bitrate = 320,
            addedAt = 789,
            mstreamFilepath = "Music/Ghostify/Road/a.mp3",
        )

        val decoded = MStreamPlaylistSidecar.decode(
            MStreamPlaylistSidecar.encode(
                playlist,
                listOf(song),
                fingerprints = mapOf(
                    "s1" to MStreamTrackFingerprint(
                        fileSize = 4096,
                        sha256 = "abc123",
                        fileModifiedAt = 555,
                    ),
                ),
            ),
        )

        assertNotNull(decoded)
        decoded!!
        assertEquals("Road", decoded.playlist.name)
        assertEquals("Owner", decoded.playlist.owner)
        assertEquals("SPOTIFY", decoded.playlist.origin)
        assertEquals("yt", decoded.playlist.sourceId)
        assertEquals("https://cover", decoded.playlist.coverUrl)
        assertEquals(7, decoded.playlist.sortOrder)
        assertEquals("title", decoded.playlist.sortField)
        assertEquals(true, decoded.playlist.sortDescending)
        assertEquals(123L, decoded.playlist.createdAt)
        assertEquals(456L, decoded.playlist.lastSyncedAt)
        val restored = decoded.songs["Music/Ghostify/Road/a.mp3"]!!
        assertEquals("yt-1", restored.spotifyId)
        assertEquals("Title", restored.title)
        assertEquals("Artist", restored.artists)
        assertEquals("Album", restored.album)
        assertEquals(1000, restored.durationMs)
        assertEquals("https://track-cover", restored.coverUrl)
        assertEquals("la la", restored.lyrics)
        assertEquals("user", restored.lyricsSource)
        assertEquals(true, restored.lyricsEdited)
        assertEquals(true, restored.metadataEdited)
        assertEquals("yt-1", restored.ytId)
        assertEquals("https://youtube/1", restored.ytUrl)
        assertEquals("YT name", restored.ytName)
        assertEquals("YT channel", restored.ytChannel)
        assertEquals(320, restored.bitrate)
        assertEquals(789L, restored.addedAt)
        assertEquals(4096L, restored.fileSize)
        assertEquals("abc123", restored.sha256)
        assertEquals(555L, restored.fileModifiedAt)
    }

    @Test
    fun encodeSkipsSongsWithoutServerPathAndHonoursOverrides() {
        val playlist = PlaylistEntity(id = "p1", spotifyId = "x", name = "Road")
        val pending = SongEntity(
            id = "s1",
            playlistId = "p1",
            spotifyId = "sp1",
            title = "Pending",
            artists = "Artist",
        )
        val uploaded = pending.copy(
            id = "s2",
            spotifyId = "sp2",
            title = "Uploaded",
            mstreamFilepath = null,
            position = 1,
        )

        val decoded = MStreamPlaylistSidecar.decode(
            MStreamPlaylistSidecar.encode(
                playlist,
                listOf(pending, uploaded),
                pathOverrides = mapOf("s2" to "Music/Ghostify/Road/two.mp3"),
            ),
        )!!

        assertEquals(setOf("Music/Ghostify/Road/two.mp3"), decoded.songs.keys)
    }

    @Test
    fun malformedOrMissingSchemaIsRejected() {
        assertNull(MStreamPlaylistSidecar.decode("not json"))
        assertNull(MStreamPlaylistSidecar.decode("{}"))
        assertNull(MStreamPlaylistSidecar.decode("""{"schema":0}"""))
    }
}
