package xyz.botolog.ghostify.player.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class LazyPlayerQueueBuilderTest {

    private lateinit var tmpDir: File

    @Before
    fun setUp() {
        tmpDir = File(System.getProperty("java.io.tmpdir"), "lazy-queue-test-${System.nanoTime()}")
        tmpDir.mkdirs()
    }

    private fun song(id: String): Song {
        val file = File(tmpDir, "$id.mp3")
        file.writeBytes(byteArrayOf(1, 2, 3))
        return Song(
            id = id,
            title = id,
            artists = "Artist",
            album = "Album",
            durationMs = 60_000L,
            filePath = file.absolutePath,
            status = SongStatus.DOWNLOADED,
        )
    }

    @Test
    fun loadMoreAccumulatesPagesAndStartSongResolvesInLaterBatch() {
        val builder = LazyPlayerQueueBuilder()
        val first = builder.buildInitial(listOf(song("s0"), song("s1")), startSongId = "s3")
        assertTrue(first is QueueBuildResult.Ready)
        assertEquals(0, (first as QueueBuildResult.Ready).startIndex)
        assertEquals(-1, builder.indexOfSongId("s3"))

        val added = builder.loadMore(listOf(song("s2"), song("s3"), song("s4")))
        assertEquals(listOf("s2", "s3", "s4"), added.map { it.songId })
        assertEquals(3, builder.indexOfSongId("s3"))

        val result = builder.toResult(startSongId = "s3") as QueueBuildResult.Ready
        assertEquals(listOf("s0", "s1", "s2", "s3", "s4"), result.items.map { it.songId })
        assertEquals(3, result.startIndex)
    }

    @Test
    fun loadMoreIgnoresDuplicateIdsAndKeepsSequentialIndices() {
        val builder = LazyPlayerQueueBuilder()
        builder.buildInitial(listOf(song("s0"), song("s1")), startSongId = null)
        builder.loadMore(listOf(song("s1"), song("s2"), song("s0")))

        val result = builder.toResult() as QueueBuildResult.Ready
        assertEquals(listOf("s0", "s1", "s2"), result.items.map { it.songId })
        assertEquals(listOf(0, 1, 2), result.items.map { it.indexInQueue })
        assertEquals(-1, builder.indexOfSongId("missing"))
    }
}
