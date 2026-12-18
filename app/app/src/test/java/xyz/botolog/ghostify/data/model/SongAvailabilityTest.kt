package xyz.botolog.ghostify.data.model

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongAvailabilityTest {

    @Test
    fun unavailableYoutubePlaceholdersAreDetected() {
        assertTrue(isUnavailableTrackMetadata("Untitled", "Unknown Artist", 0))
        assertTrue(isUnavailableTrackMetadata("[Deleted video]", "Unknown Artist", 0))
        assertTrue(isUnavailableTrackMetadata("Private video", "", 0))
        assertTrue(isUnavailableTrackMetadata(null, null, 0))
    }

    @Test
    fun realTracksAreNotTreatedAsPlaceholders() {
        assertFalse(isUnavailableTrackMetadata("Real Song", "Artist", 180_000))
        assertFalse(isUnavailableTrackMetadata("Untitled", "Artist", 0))
        assertFalse(isUnavailableTrackMetadata("Real Song", "Unknown Artist", 0))
        assertFalse(isUnavailableTrackMetadata("Untitled", "Unknown Artist", 180_000))
    }
}
