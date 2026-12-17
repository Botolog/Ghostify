package xyz.botolog.ghostify.mstream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MStreamUrlTest {

    @Test
    fun normalizesHttpsUrlAndTrimsTrailingSlash() {
        assertEquals(
            "https://music.example.com",
            MStreamUrl.normalizeBaseUrl("  https://music.example.com/  "),
        )
    }

    @Test
    fun preservesReverseProxyPathPrefix() {
        assertEquals(
            "https://example.com/mstream",
            MStreamUrl.normalizeBaseUrl("https://example.com/mstream/"),
        )
    }

    @Test
    fun stripsUserInfoFromUrl() {
        assertEquals(
            "https://music.example.com",
            MStreamUrl.normalizeBaseUrl("https://user:pass@music.example.com/"),
        )
    }

    @Test
    fun rejectsCleartextHttp() {
        val error = assertThrows(MStreamException::class.java) {
            MStreamUrl.normalizeBaseUrl("http://music.example.com")
        }
        assertEquals(MStreamErrorKind.INSECURE_URL, error.kind)
    }

    @Test
    fun rejectsBlankMalformedAndQueryUrls() {
        assertEquals(
            MStreamErrorKind.INVALID_URL,
            assertThrows(MStreamException::class.java) { MStreamUrl.normalizeBaseUrl(" ") }.kind,
        )
        assertEquals(
            MStreamErrorKind.INVALID_URL,
            assertThrows(MStreamException::class.java) { MStreamUrl.normalizeBaseUrl("https://") }.kind,
        )
        assertEquals(
            MStreamErrorKind.INVALID_URL,
            assertThrows(MStreamException::class.java) {
                MStreamUrl.normalizeBaseUrl("https://example.com/?token=x")
            }.kind,
        )
        assertEquals(
            MStreamErrorKind.INVALID_URL,
            assertThrows(MStreamException::class.java) {
                MStreamUrl.normalizeBaseUrl("https://example.com/#frag")
            }.kind,
        )
    }

    @Test
    fun encodesSegmentsAndPathsWithRfc3986UnreservedCharacters() {
        assertEquals("a%20b%2Bc", MStreamUrl.encodeSegment("a b+c"))
        assertEquals("Music/Ghostify/Artist%20-%20Title.mp3", MStreamUrl.encodePath("Music/Ghostify/Artist - Title.mp3"))
        assertEquals("/Music/Ghostify", MStreamUrl.encodePathForHeader("/Music/Ghostify"))
        assertEquals("/Music/Ghostify", MStreamUrl.encodePathForHeader("Music/Ghostify/"))
    }
}
