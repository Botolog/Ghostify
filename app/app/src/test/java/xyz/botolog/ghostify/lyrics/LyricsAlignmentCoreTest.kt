package xyz.botolog.ghostify.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class LyricsAlignmentCoreTest {

    @Test
    fun melFilterbankMatchesLibrosaSlaneyBank() {
        val bank = buildMelFilterbank()
        assertEquals(64, bank.size)
        assertEquals(513, bank[0].size)
        assertEquals(0.006001839f, bank[0][4], 1e-6f)
        assertEquals(0.013504137f, bank[0][5], 1e-6f)
        assertEquals(0f, bank[20][10], 0f)
        assertEquals(0f, bank[63][512], 0f)
    }

    @Test
    fun frontendMatchesReferenceLogMelAndNormalization() {
        val samples = FloatArray(32_000) { i ->
            val t = i.toDouble() / 16_000.0
            (
                0.2 * sin(2 * PI * 440.0 * t) +
                    0.1 * sin(2 * PI * (200.0 + 300.0 * t) * t) +
                    0.05 * sin(2 * PI * 2500.0 * t)
                ).toFloat()
        }
        val mel = waveformToLogMel(samples)
        assertEquals(64, mel.bands)
        assertEquals(101, mel.frames)
        val logmel = mel.data
        assertEquals(-2.468871f, logmel[0 * 101 + 0], 0.01f)
        assertEquals(-76.62372f, logmel[0 * 101 + 50], 0.02f)
        assertEquals(-8.771303f, logmel[0 * 101 + 100], 0.01f)
        assertEquals(-23.268406f, logmel[20 * 101 + 0], 0.01f)
        assertEquals(-40.72544f, logmel[63 * 101 + 100], 0.01f)

        val filtered = medianFilterLogmel(mel)
        assertEquals(-2.468871f, filtered.data[0 * 101 + 0], 0.01f)
        assertEquals(-73.6018f, filtered.data[0 * 101 + 50], 0.02f)

        val norm = normalizeMel(filtered)
        assertEquals(1.8861445f, norm[0 * 101 + 0], 0.03f)
        assertEquals(-0.098886885f, norm[0 * 101 + 50], 0.03f)
        assertEquals(1.7102693f, norm[0 * 101 + 100], 0.03f)
        assertEquals(1.0318013f, norm[20 * 101 + 0], 0.03f)
        assertEquals(1.5962098f, norm[63 * 101 + 100], 0.03f)
    }

    @Test
    fun encodeTextsMatchesReferenceLayoutAndUnknownHandling() {
        val vocab = mapOf(
            "<pad>" to 0, "<unk>" to 1, " " to 2, "a" to 3, "e" to 4, "i" to 5,
            "l" to 6, "n" to 7, "r" to 8, "s" to 9, "t" to 10, "h" to 11, "f" to 12,
            "o" to 13, "d" to 14, "," to 15, "w" to 16, "p" to 17, "u" to 18, "c" to 19,
            "!" to 20, "m" to 21, "ä" to 22, "ö" to 23, "ü" to 24, "ß" to 25,
        )
        val texts = listOf(
            "First line here",
            "Second line, with punctuation!",
            "  Trim  Me  ",
            "ÄÖüß",
        )
        val encoded = encodeTexts(texts, vocab)
        assertEquals(4, encoded.lineCount)
        val expectedRow0 = listOf(12L, 5L, 8L, 9L, 10L, 2L, 6L, 5L, 7L, 4L, 2L, 11L)
        for (i in expectedRow0.indices) {
            assertEquals(expectedRow0[i], encoded.ids[i])
        }
        val maskSums = listOf(15f, 30f, 12f, 4f)
        for (row in 0 until 4) {
            var sum = 0f
            for (j in 0 until ALIGN_MAX_CHARS) sum += encoded.mask[row * ALIGN_MAX_CHARS + j]
            assertEquals(maskSums[row], sum, 0f)
        }
        val row2Base = 2 * ALIGN_MAX_CHARS
        assertEquals(
            listOf(2L, 2L, 10L, 8L, 5L, 21L, 2L, 2L),
            (0 until 8).map { encoded.ids[row2Base + it] },
        )
        val row3Base = 3 * ALIGN_MAX_CHARS
        assertEquals(
            listOf(22L, 23L, 24L, 25L, 0L, 0L),
            (0 until 6).map { encoded.ids[row3Base + it] },
        )
    }

    @Test
    fun lineNumericFeaturesMatchReference() {
        val texts = listOf(
            "First line here",
            "Second line, with punctuation!",
            "  Trim  Me  ",
            "ÄÖüß",
        )
        val rRel = floatArrayOf(0f, 1.5f, 4.0f, 9.25f)
        val centers = floatArrayOf(1.0f, 2.5f, 5.0f, 10.25f)
        val num = buildLineNumeric(rRel, texts, centers, 30f)
        assertEquals(4 * 15, num.size)
        val expectedRow0 = floatArrayOf(
            0.0f, 0.0f, 0.3f, 0.3f, 0.3f, 0.0f, 0.04f, 0.0f, 0.36f, 0.033333335f,
            0.1f, 1.0f, 0.0f, -0.36f, -0.15f,
        )
        val expectedRow1 = floatArrayOf(
            0.075f, 0.3f, 0.5f, 0.4f, 0.6f, 0.33333334f, 0.04f, 0.05f, 0.43f, 0.083333336f,
            0.1f, 0.0f, 0.0f, -0.06f, -0.1f,
        )
        val expectedRow3 = floatArrayOf(
            0.4625f, 1.05f, 0.0f, 0.1f, 0.08f, 1.0f, 0.04f, 0.30833334f, 0.22f, 0.34166667f,
            0.1f, 0.0f, 1.0f, 0.76f, 0.525f,
        )
        for (i in 0 until 15) {
            assertEquals(expectedRow0[i], num[i], 1e-4f)
            assertEquals(expectedRow1[i], num[15 + i], 1e-4f)
            assertEquals(expectedRow3[i], num[45 + i], 1e-4f)
        }
    }

    @Test
    fun rigidFirstLinePlacementMatchesReferenceCorrelation() {
        val activity = FloatArray(200) { i ->
            (
                0.5 + 0.4 * sin(i * 0.31) + 0.2 * cos(i * 0.123)
                ).toFloat()
        }
        val entries = listOf(
            AlignmentLyric(0.8, "hello world"),
            AlignmentLyric(2.1, "second line"),
            AlignmentLyric(3.0, "third line"),
        )
        val p0 = rigidFirstLinePlacement(activity, entries)
        assertNotNull(p0)
        assertEquals(0.34, p0!!, 1e-9)
    }

    @Test
    fun localViterbiMatchesReferenceDecode() {
        val n = 4
        val m = 11
        val logits = FloatArray(n * m)
        for (i in 0 until n) {
            for (j in 0 until m) {
                logits[i * m + j] = (
                    -0.08 * (j - 5) * (j - 5) +
                        0.7 * (i + 1) * (j - 5) -
                        0.05 * i * j
                    ).toFloat()
            }
        }
        val rough = floatArrayOf(0f, 1.1f, 2.0f, 3.4f)
        val centers = floatArrayOf(0.5f, 1.5f, 2.7f, 4.0f)
        val offs = FloatArray(m) { j -> ((j - 5) / 25.0).toFloat() }
        val pred = localViterbi(
            logits = logits,
            lineCount = n,
            offsetCount = m,
            centersSec = centers,
            roughRelSec = rough,
            offsSec = offs,
            topk = 4,
            alpha = 0.25,
            tauGap = 0.3,
            minGapSec = 0.02,
            refine = true,
            refineRadius = 2,
        )
        val expected = floatArrayOf(0.6465212f, 1.6770948f, 2.8878033f, 4.1937733f)
        for (i in 0 until n) assertEquals("line $i", expected[i], pred[i], 1e-4f)
        val conf = logitsConfidence(logits, n, m)
        assertEquals(0.58776805, conf, 1e-5)
    }

    @Test
    fun parseAndFormatAlignedLrcRoundTripsTimestampsAndText() {
        val parsed = parseAlignmentLyrics(
            "[00:01.20] A\n[00:05.00][00:06.00]B\nplain line\n[1:02.5] C\n",
        )
        assertEquals(
            listOf(
                AlignmentLyric(1.2, "A"),
                AlignmentLyric(5.0, "B"),
                AlignmentLyric(6.0, "B"),
                AlignmentLyric(62.5, "C"),
            ),
            parsed,
        )
        val entries = listOf(
            AlignmentLyric(1.2, "First line here"),
            AlignmentLyric(3.3, "Second line here"),
            AlignmentLyric(5.1, "Third line here"),
        )
        val formatted = formatAlignedLyrics(
            floatArrayOf(1.0149435f, 3.0563765f, 5.0475163f),
            entries,
        )
        assertEquals(
            "[00:01.01] First line here\n[00:03.06] Second line here\n[00:05.05] Third line here",
            formatted,
        )
        assertTrue(parseAlignmentLyrics(formatted).size == 3)
    }
}
