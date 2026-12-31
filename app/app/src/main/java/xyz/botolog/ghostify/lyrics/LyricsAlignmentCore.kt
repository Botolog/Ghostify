package xyz.botolog.ghostify.lyrics

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure DSP and model-pre/post-processing for the on-device non-rigid lyric aligner.
 *
 * Everything in this file is deterministic Kotlin with no Android dependencies, mirroring the
 * reference Python pipeline (`audio_frontend.py`, `nonrigid_dataset.py`, `nonrigid_decode.py`)
 * exactly enough that the ONNX encoder/refiner sees the same tensors it was trained with.
 */

internal const val ALIGN_SAMPLE_RATE = 16000
internal const val ALIGN_N_FFT = 1024
internal const val ALIGN_HOP_LENGTH = 320
internal const val ALIGN_N_MELS = 64
internal const val ALIGN_F_MIN = 50.0
internal const val ALIGN_F_MAX = 8000.0
internal const val ALIGN_FRAME_SEC = ALIGN_HOP_LENGTH.toDouble() / ALIGN_SAMPLE_RATE
internal const val ALIGN_MAX_CHARS = 72
internal const val ALIGN_NUM_FEATS = 15
internal const val ALIGN_FPS = 25.0

/** One timed lyric line. [startSec] is an absolute timestamp in seconds. */
internal data class AlignmentLyric(val startSec: Double, val text: String)

/** Log-mel spectrogram stored band-major: `data[band * frames + frame]`. */
internal data class MelSpectrogram(val bands: Int, val frames: Int, val data: FloatArray)

/** A lyric line span used to build the rigid-placement activity mask. */
internal data class LyricSegment(val startSec: Double, val endSec: Double, val text: String)

/** Encoded lyric text: row-major `[line][char]` id and mask tensors. */
internal data class TextEncoding(val lineCount: Int, val ids: LongArray, val mask: FloatArray)

private val ALIGN_TIME_TAG_RE = Regex("""\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?\]""")

/**
 * Parses an LRC into sorted `(start, text)` pairs.
 *
 * Mirrors the reference `lrc_utils.parse_lrc`: multiple tags on one line expand into one entry
 * per tag, tags with 1–3 fractional digits are accepted, and untimed lines are ignored.
 */
internal fun parseAlignmentLyrics(lrc: String): List<AlignmentLyric> {
    val entries = ArrayList<AlignmentLyric>()
    for (raw in lrc.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty()) continue
        val tags = ALIGN_TIME_TAG_RE.findAll(line).toList()
        if (tags.isEmpty()) continue
        val lyric = ALIGN_TIME_TAG_RE.replace(line, "").trim()
        for (tag in tags) {
            val groups = tag.groupValues
            val minutes = groups[1].toIntOrNull() ?: continue
            val seconds = groups[2].toIntOrNull() ?: continue
            val frac = groups[3]
            val fracValue = if (frac.isEmpty()) {
                0.0
            } else {
                (frac.toLongOrNull() ?: 0L) / 10.0.pow(frac.length.toDouble())
            }
            entries.add(AlignmentLyric(minutes * 60.0 + seconds + fracValue, lyric))
        }
    }
    return entries.sortedBy { it.startSec }
}

/** Formats corrected absolute starts back into the two-decimal LRC the app displays. */
internal fun formatAlignedLyrics(timesSec: FloatArray, entries: List<AlignmentLyric>): String {
    val sorted = entries.sortedBy { it.startSec }
    return timesSec.zip(sorted).joinToString("\n") { (seconds, entry) ->
        val centis = max(0L, Math.rint(max(0.0, seconds.toDouble()) * 100.0).toLong())
        val minutes = centis / 6000L
        val secs = (centis % 6000L) / 100L
        val cs = centis % 100L
        String.format(Locale.US, "[%02d:%02d.%02d] %s", minutes, secs, cs, entry.text)
    }
}

// ── Mel front-end ───────────────────────────────────────────────────

private fun hzToMel(hz: Double): Double {
    val fMin = 0.0
    val fSp = 200.0 / 3.0
    val minLogHz = 1000.0
    val minLogMel = (minLogHz - fMin) / fSp
    val logStep = ln(6.4) / 27.0
    return if (hz >= minLogHz) {
        minLogMel + ln(hz / minLogHz) / logStep
    } else {
        (hz - fMin) / fSp
    }
}

private fun melToHz(mel: Double): Double {
    val fMin = 0.0
    val fSp = 200.0 / 3.0
    val minLogHz = 1000.0
    val minLogMel = (minLogHz - fMin) / fSp
    val logStep = ln(6.4) / 27.0
    return if (mel >= minLogMel) {
        minLogHz * exp(logStep * (mel - minLogMel))
    } else {
        fMin + fSp * mel
    }
}

/** Builds the Slaney-normalised 64x513 mel filterbank used by the reference front-end. */
internal fun buildMelFilterbank(): Array<FloatArray> {
    val nBins = ALIGN_N_FFT / 2 + 1
    val nMel = ALIGN_N_MELS
    val minMel = hzToMel(ALIGN_F_MIN)
    val maxMel = hzToMel(ALIGN_F_MAX)
    val melF = DoubleArray(nMel + 2) { i ->
        melToHz(minMel + (maxMel - minMel) * i.toDouble() / (nMel + 1).toDouble())
    }
    val fdiff = DoubleArray(nMel + 1) { i -> melF[i + 1] - melF[i] }
    val fftFreqs = DoubleArray(nBins) { k -> k.toDouble() * ALIGN_SAMPLE_RATE / ALIGN_N_FFT }
    val weights = Array(nMel) { FloatArray(nBins) }
    for (band in 0 until nMel) {
        val enorm = 2.0 / (melF[band + 2] - melF[band])
        val lowerDen = fdiff[band]
        val upperDen = fdiff[band + 1]
        for (k in 0 until nBins) {
            val lower = (fftFreqs[k] - melF[band]) / lowerDen
            val upper = (melF[band + 2] - fftFreqs[k]) / upperDen
            val triangle = max(0.0, min(lower, upper)).toFloat()
            weights[band][k] = (triangle.toDouble() * enorm).toFloat()
        }
    }
    return weights
}

private val MEL_FILTERBANK: Array<FloatArray> by lazy { buildMelFilterbank() }

private class SparseMelBand(val bins: IntArray, val weights: FloatArray)

private val SPARSE_MEL_BANDS: Array<SparseMelBand> by lazy {
    Array(MEL_FILTERBANK.size) { band ->
        val row = MEL_FILTERBANK[band]
        var count = 0
        for (weight in row) if (weight != 0f) count++
        val bins = IntArray(count)
        val weights = FloatArray(count)
        var cursor = 0
        for (k in row.indices) {
            val weight = row[k]
            if (weight != 0f) {
                bins[cursor] = k
                weights[cursor] = weight
                cursor++
            }
        }
        SparseMelBand(bins, weights)
    }
}

private val HANN_WINDOW: FloatArray by lazy {
    FloatArray(ALIGN_N_FFT) { i ->
        (0.5 - 0.5 * cos(2.0 * PI * i.toDouble() / ALIGN_N_FFT.toDouble())).toFloat()
    }
}

/**
 * Cached power-of-two complex FFT plan.
 *
 * Forward transform uses the `exp(-2πikn/N)` convention and the inverse divides by `N`, matching
 * the `numpy.fft.rfft` / `irfft` pairs in the reference implementation.
 */
internal class FftPlan(val n: Int) {
    private val bitRev = IntArray(n)
    private val cosTable: DoubleArray
    private val sinTable: DoubleArray

    init {
        require(n > 0 && (n and (n - 1)) == 0) { "FFT length must be a power of two: $n" }
        var levels = 0
        while ((1 shl levels) < n) levels++
        for (i in 0 until n) {
            var x = i
            var reversed = 0
            for (b in 0 until levels) {
                reversed = (reversed shl 1) or (x and 1)
                x = x shr 1
            }
            bitRev[i] = reversed
        }
        cosTable = DoubleArray(n / 2) { k -> cos(2.0 * PI * k.toDouble() / n.toDouble()) }
        sinTable = DoubleArray(n / 2) { k -> sin(2.0 * PI * k.toDouble() / n.toDouble()) }
    }

    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        for (i in 0 until n) {
            val j = bitRev[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len ushr 1
            val step = n / len
            var start = 0
            while (start < n) {
                for (k in 0 until half) {
                    val twIndex = k * step
                    val wr = cosTable[twIndex]
                    val wi = if (inverse) sinTable[twIndex] else -sinTable[twIndex]
                    val right = start + k + half
                    val r1 = re[start + k]
                    val i1 = im[start + k]
                    val r2 = re[right]
                    val i2 = im[right]
                    val tr = wr * r2 - wi * i2
                    val ti = wr * i2 + wi * r2
                    re[start + k] = r1 + tr
                    im[start + k] = i1 + ti
                    re[right] = r1 - tr
                    im[right] = i1 - ti
                }
                start += len
            }
            len = len shl 1
        }
        if (inverse) {
            val scale = 1.0 / n.toDouble()
            for (i in 0 until n) {
                re[i] *= scale
                im[i] *= scale
            }
        }
    }
}

/**
 * Converts mono 16 kHz float samples into a 64-band log-mel spectrogram.
 *
 * Matches `waveform_to_logmel` (Hann window, centered constant-padding, power 2.0, Slaney mel
 * filterbank, 10*log10 floor 1e-10) from the reference front-end.
 */
internal fun waveformToLogMel(samples: FloatArray): MelSpectrogram {
    val frames = 1 + samples.size / ALIGN_HOP_LENGTH
    val output = FloatArray(ALIGN_N_MELS * frames)
    val plan = FftPlan(ALIGN_N_FFT)
    val re = DoubleArray(ALIGN_N_FFT)
    val im = DoubleArray(ALIGN_N_FFT)
    val power = FloatArray(ALIGN_N_FFT / 2 + 1)
    val bandSums = DoubleArray(ALIGN_N_MELS)
    val window = HANN_WINDOW
    val pad = ALIGN_N_FFT / 2
    val bands = SPARSE_MEL_BANDS

    for (t in 0 until frames) {
        val frameStart = t * ALIGN_HOP_LENGTH - pad
        for (s in 0 until ALIGN_N_FFT) {
            val idx = frameStart + s
            val sample = if (idx in samples.indices) samples[idx] else 0f
            re[s] = (sample * window[s]).toDouble()
            im[s] = 0.0
        }
        plan.transform(re, im, inverse = false)
        for (k in power.indices) {
            power[k] = (re[k] * re[k] + im[k] * im[k]).toFloat()
        }
        for (b in 0 until ALIGN_N_MELS) {
            val band = bands[b]
            var sum = 0.0
            for (i in band.bins.indices) {
                sum += power[band.bins[i]].toDouble() * band.weights[i].toDouble()
            }
            bandSums[b] = sum
        }
        for (b in 0 until ALIGN_N_MELS) {
            val mel = max(bandSums[b], 1e-10).toFloat()
            output[b * frames + t] = 10f * log10(mel)
        }
    }
    return MelSpectrogram(ALIGN_N_MELS, frames, output)
}

/** Width-5 temporal median filter with edge replication. */
internal fun medianFilterLogmel(mel: MelSpectrogram, width: Int = 5): MelSpectrogram {
    if (width <= 1) return mel.copy(data = mel.data.copyOf())
    val bands = mel.bands
    val frames = mel.frames
    val src = mel.data
    val out = FloatArray(src.size)
    if (width == 5) {
        for (b in 0 until bands) {
            val base = b * frames
            for (t in 0 until frames) {
                val i0 = max(0, min(frames - 1, t - 2))
                val i1 = max(0, min(frames - 1, t - 1))
                val i2 = t
                val i3 = max(0, min(frames - 1, t + 1))
                val i4 = max(0, min(frames - 1, t + 2))
                var a = src[base + i0]
                var bb = src[base + i1]
                if (a > bb) { val tmp = a; a = bb; bb = tmp }
                var c = src[base + i2]
                var d = src[base + i3]
                if (c > d) { val tmp = c; c = d; d = tmp }
                if (a > c) { val tmp = a; a = c; c = tmp }
                if (bb > d) { val tmp = bb; bb = d; d = tmp }
                if (bb > c) { val tmp = bb; bb = c; c = tmp }
                val e = src[base + i4]
                out[base + t] = min(max(e, bb), c)
            }
        }
    } else {
        val half = width / 2
        val window = FloatArray(width)
        for (b in 0 until bands) {
            val base = b * frames
            for (t in 0 until frames) {
                for (k in 0 until width) {
                    val idx = max(0, min(frames - 1, t + k - half))
                    window[k] = src[base + idx]
                }
                window.sort()
                out[base + t] = window[half]
            }
        }
    }
    return MelSpectrogram(bands, frames, out)
}

/**
 * Per-track standardisation plus static per-band centering, matching `normalize_mel`.
 * Returns the normalised band-major data.
 */
internal fun normalizeMel(mel: MelSpectrogram): FloatArray {
    val data = mel.data
    val frames = mel.frames
    var sum = 0.0
    for (v in data) sum += v.toDouble()
    val mean = sum / data.size.toDouble()
    var variance = 0.0
    for (v in data) {
        val d = v.toDouble() - mean
        variance += d * d
    }
    val std = sqrt(variance / data.size.toDouble())
    val norm = FloatArray(data.size) { i ->
        ((data[i].toDouble() - mean) / (std + 1e-6)).toFloat()
    }
    for (b in 0 until mel.bands) {
        val base = b * frames
        var rowSum = 0.0
        for (t in 0 until frames) rowSum += norm[base + t].toDouble()
        val rowMean = rowSum / frames.toDouble()
        for (t in 0 until frames) {
            norm[base + t] = (norm[base + t].toDouble() - rowMean).toFloat()
        }
    }
    return norm
}

// ── Text and numeric line features ──────────────────────────────────

internal fun encodeTexts(
    texts: List<String>,
    vocab: Map<String, Int>,
    maxChars: Int = ALIGN_MAX_CHARS,
): TextEncoding {
    val n = texts.size
    val ids = LongArray(n * maxChars)
    val mask = FloatArray(n * maxChars)
    for (i in 0 until n) {
        val cleaned = texts[i].lowercase()
            .replace("\n", " ")
            .replace("\r", " ")
            .replace("\t", " ")
        var pos = 0
        var slot = 0
        val base = i * maxChars
        while (pos < cleaned.length && slot < maxChars) {
            val cp = cleaned.codePointAt(pos)
            val token = vocab[String(Character.toChars(cp))] ?: 1
            ids[base + slot] = token.toLong()
            mask[base + slot] = 1f
            pos += Character.charCount(cp)
            slot++
        }
        if (slot == 0 && maxChars > 0) {
            mask[base] = 1f
        }
    }
    return TextEncoding(n, ids, mask)
}

private fun countWords(text: String): Int {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return 0
    var count = 0
    var inWord = false
    for (ch in trimmed) {
        if (ch.isWhitespace()) {
            inWord = false
        } else if (!inWord) {
            count++
            inWord = true
        }
    }
    return count
}

private fun clip(value: Float, lo: Float, hi: Float): Float = min(max(value, lo), hi)

/**
 * Builds the per-line numeric feature rows used by the refiner.
 * Returns row-major `[line][feature]`, matching `build_line_numeric`.
 */
internal fun buildLineNumeric(
    rRel: FloatArray,
    texts: List<String>,
    centers: FloatArray,
    duration: Float,
    extended: Boolean = false,
): FloatArray {
    val n = texts.size
    val columns = if (extended) 20 else ALIGN_NUM_FEATS
    val out = FloatArray(n * columns)
    val gapPrev = FloatArray(n)
    val gapNext = FloatArray(n)
    if (n > 1) {
        for (i in 1 until n) {
            val gap = max(0f, rRel[i] - rRel[i - 1])
            gapPrev[i] = gap
            gapNext[i - 1] = gap
        }
    }
    val words = FloatArray(n) { max(1, countWords(texts[it])).toFloat() }
    val chars = FloatArray(n) { texts[it].codePointCount(0, texts[it].length).toFloat() }
    val estDur = FloatArray(n) { clip(0.75f + 0.35f * words[it], 0.75f, 10f) }

    for (i in 0 until n) {
        val base = i * columns
        val idx = i.toFloat()
        val prevEst = if (i == 0) estDur[0] else estDur[i - 1]
        out[base + 0] = clip(rRel[i] / 20f, -4f, 4f)
        out[base + 1] = clip(gapPrev[i] / 5f, -4f, 4f)
        out[base + 2] = clip(gapNext[i] / 5f, -4f, 4f)
        out[base + 3] = clip(words[i] / 10f, 0f, 5f)
        out[base + 4] = clip(chars[i] / 50f, 0f, 6f)
        out[base + 5] = idx / max(1f, n - 1f)
        out[base + 6] = n / 100f
        out[base + 7] = clip(rRel[i] / duration, -2f, 3f)
        out[base + 8] = clip(estDur[i] / 5f, 0f, 3f)
        out[base + 9] = clip(centers[i] / duration, -2f, 3f)
        out[base + 10] = min(3f, duration / 300f)
        out[base + 11] = if (i == 0) 1f else 0f
        out[base + 12] = if (i == n - 1) 1f else 0f
        out[base + 13] = clip((gapPrev[i] - prevEst) / 5f, -2f, 4f)
        out[base + 14] = clip((gapPrev[i] - gapNext[i]) / 10f, -3f, 3f)
        if (extended) {
            out[base + 15] = clip((gapNext[i] - estDur[i]) / 5f, -2f, 4f)
            out[base + 16] = 0f
            out[base + 17] = 0f
            out[base + 18] = 0f
            out[base + 19] = 0f
        }
    }
    if (extended) {
        val posGaps = ArrayList<Float>()
        for (g in gapPrev) if (g > 0f) posGaps.add(g)
        var medGap = if (posGaps.isEmpty()) 3f else {
            posGaps.sort()
            val m = posGaps.size
            if (m % 2 == 1) posGaps[m / 2] else (posGaps[m / 2 - 1] + posGaps[m / 2]) * 0.5f
        }
        medGap = max(medGap, 0.5f)
        for (i in 0 until n) {
            val base = i * columns
            val prevEst = if (i == 0) estDur[0] else estDur[i - 1]
            out[base + 16] = clip((gapPrev[i] - medGap) / medGap, -3f, 3f)
            out[base + 17] = clip((gapNext[i] - medGap) / medGap, -3f, 3f)
            out[base + 18] = clip(gapPrev[i] / max(prevEst, 0.5f), 0f, 6f) / 3f
            out[base + 19] = clip(gapNext[i] / max(estDur[i], 0.5f), 0f, 6f) / 3f
        }
    }
    return out
}

// ── Rigid first-line placement ──────────────────────────────────────

/** Heuristic line spans from starts alone, matching `estimate_segments_from_starts`. */
internal fun estimateSegmentsFromStarts(entries: List<AlignmentLyric>): List<LyricSegment> {
    val cleaned = entries.sortedBy { it.startSec }
    val segments = ArrayList<LyricSegment>(cleaned.size)
    for (i in cleaned.indices) {
        val (start, text) = cleaned[i]
        val nWords = max(1, countWords(text))
        val est = min(max(0.75 + 0.35 * nWords, 3.0 * 0.25), 10.0)
        val end = if (i + 1 < cleaned.size && cleaned[i + 1].startSec > start) {
            val gap = cleaned[i + 1].startSec - start
            if (gap <= 5.0) start + max(0.35, gap - 0.35) else start + est
        } else {
            start + est
        }
        segments.add(LyricSegment(start, max(end, start + 0.05), text))
    }
    return segments
}

private fun markInterval(mask: FloatArray, start: Double, end: Double, value: Float) {
    if (end <= start) return
    val t = mask.size
    val i0 = ceil(start / ALIGN_FRAME_SEC - 1e-9).toInt().coerceIn(0, t)
    val i1 = ceil(end / ALIGN_FRAME_SEC - 1e-9).toInt().coerceIn(0, t)
    for (i in i0 until i1) mask[i] = value
}

private fun markOnset(mask: FloatArray, onset: Double, value: Float = 1.5f, width: Int = 3) {
    val t = mask.size
    val i0 = Math.rint(onset / ALIGN_FRAME_SEC).toInt().coerceIn(0, t)
    val i1 = min(t, i0 + width)
    for (i in i0 until i1) mask[i] = max(mask[i], value)
}

/** Builds the 50 Hz lyric mask used for rigid first-line placement. */
internal fun buildLyricMask(segments: List<LyricSegment>, frames: Int): FloatArray {
    val mask = FloatArray(frames) { -0.5f }
    for (seg in segments) markInterval(mask, seg.startSec, seg.endSec, 1f)
    for (seg in segments) markOnset(mask, seg.startSec)
    return mask
}

/**
 * Correlation-based placement of the first lyric line against the encoder's activity curve.
 *
 * @return absolute first-line timestamp in seconds, or `null` if the mask has no active frames.
 */
internal fun rigidFirstLinePlacement(
    activity: FloatArray,
    entries: List<AlignmentLyric>,
): Double? {
    if (entries.isEmpty()) return null
    val t = activity.size
    val sorted = entries.sortedBy { it.startSec }
    val first = sorted[0].startSec
    val relative = sorted.map { AlignmentLyric(it.startSec - first, it.text) }
    val segments = estimateSegmentsFromStarts(relative)
    val fullMask = buildLyricMask(segments, t)
    var lastActive = -1
    for (i in fullMask.indices) if (fullMask[i] > 0f) lastActive = i
    if (lastActive < 0) return null
    val span = min(lastActive + 1, t)
    val maxPlacement = max(0, t - span)
    val lyric = FloatArray(t)
    var activeCount = 0
    for (i in 0 until span) {
        lyric[i] = fullMask[i]
        if (lyric[i] > 0f) activeCount++
    }
    var nFft = 1
    while (nFft < 2 * t) nFft *= 2
    val plan = FftPlan(nFft)
    val aRe = DoubleArray(nFft)
    val aIm = DoubleArray(nFft)
    val lRe = DoubleArray(nFft)
    val lIm = DoubleArray(nFft)
    for (i in 0 until t) {
        aRe[i] = activity[i].toDouble()
        lRe[i] = lyric[i].toDouble()
    }
    plan.transform(aRe, aIm, inverse = false)
    plan.transform(lRe, lIm, inverse = false)
    for (k in 0 until nFft) {
        val ar = aRe[k]
        val ai = aIm[k]
        val lr = lRe[k]
        val li = lIm[k]
        // fa * conj(fl)
        aRe[k] = ar * lr + ai * li
        aIm[k] = ai * lr - ar * li
    }
    plan.transform(aRe, aIm, inverse = true)
    val denom = max(1.0, activeCount.toDouble())
    var bestIndex = 0
    var bestScore = Double.NEGATIVE_INFINITY
    for (i in 0..maxPlacement) {
        val score = aRe[i] / denom
        if (score > bestScore) {
            bestScore = score
            bestIndex = i
        }
    }
    return bestIndex * ALIGN_FRAME_SEC
}

// ── Decoding ────────────────────────────────────────────────────────

/**
 * Decodes monotone per-line start times from local-offset logits, matching `local_viterbi`.
 *
 * @param logits row-major `[line][offset]` logits.
 * @param centersSec rough line centers in seconds.
 * @param roughRelSec rough relative starts (used for expected-gap transition).
 * @param offsSec offset grid in seconds.
 */
internal fun localViterbi(
    logits: FloatArray,
    lineCount: Int,
    offsetCount: Int,
    centersSec: FloatArray,
    roughRelSec: FloatArray,
    offsSec: FloatArray,
    topk: Int = 16,
    alpha: Double = 0.25,
    tauGap: Double = 0.3,
    minGapSec: Double = 0.02,
    refine: Boolean = true,
    refineRadius: Int = 4,
): FloatArray {
    val n = lineCount
    val m = offsetCount
    if (n == 0) return FloatArray(0)
    val k = max(1, min(topk, m))

    // Row-wise log-softmax.
    val logp = DoubleArray(n * m)
    for (i in 0 until n) {
        val base = i * m
        var mx = Double.NEGATIVE_INFINITY
        for (j in 0 until m) {
            val v = logits[base + j].toDouble()
            if (v > mx) mx = v
        }
        var sumExp = 0.0
        for (j in 0 until m) sumExp += exp(logits[base + j].toDouble() - mx)
        val logZ = mx + ln(sumExp)
        for (j in 0 until m) logp[base + j] = logits[base + j].toDouble() - logZ
    }

    var centerBin = 0
    var bestCenterDist = Double.POSITIVE_INFINITY
    for (j in 0 until m) {
        val d = abs(offsSec[j].toDouble())
        if (d < bestCenterDist) {
            bestCenterDist = d
            centerBin = j
        }
    }

    val candBin = IntArray(n * k)
    val lp = DoubleArray(n * k)
    val times = DoubleArray(n * k)
    val order = IntArray(m)
    for (i in 0 until n) {
        val base = i * m
        for (j in 0 until m) order[j] = j
        // Top-K by log-probability. Selection uses a full shuffle-free sort for determinism.
        val sorted = order.sortedWith(compareByDescending<Int> { logp[base + it] }.thenBy { it })
        val selected = IntArray(k)
        for (j in 0 until k) selected[j] = sorted[j]
        var hasCenter = false
        for (j in 0 until k) if (selected[j] == centerBin) hasCenter = true
        if (!hasCenter) selected[k - 1] = centerBin
        val ordered = selected.sortedWith(compareByDescending<Int> { logp[base + it] }.thenBy { it })
        for (j in 0 until k) {
            val bin = ordered[j]
            candBin[i * k + j] = bin
            lp[i * k + j] = logp[base + bin]
            times[i * k + j] = centersSec[i].toDouble() + offsSec[bin].toDouble()
        }
    }

    val expGap = DoubleArray(max(0, n - 1)) { i ->
        max(0.0, roughRelSec[i + 1].toDouble() - roughRelSec[i].toDouble())
    }
    val minGapEff = if (n > 1) {
        var minCenterDiff = Double.POSITIVE_INFINITY
        for (i in 1 until n) {
            val diff = centersSec[i].toDouble() - centersSec[i - 1].toDouble()
            if (diff < minCenterDiff) minCenterDiff = diff
        }
        min(minGapSec, max(0.0, minCenterDiff * 0.5))
    } else {
        minGapSec
    }

    val neg = -1e30
    val dp = DoubleArray(n * k) { neg }
    val back = IntArray(n * k)
    for (j in 0 until k) dp[j] = lp[j]
    for (i in 1 until n) {
        val g = expGap[i - 1]
        for (curr in 0 until k) {
            var best = neg
            var bestPrev = 0
            val currTime = times[i * k + curr]
            for (prev in 0 until k) {
                val diff = currTime - times[(i - 1) * k + prev]
                if (diff < minGapEff) continue
                val z = (diff - g) / max(1e-3, tauGap)
                val trans = -alpha * ln(1.0 + z * z)
                val cand = dp[(i - 1) * k + prev] + trans
                if (cand > best) {
                    best = cand
                    bestPrev = prev
                }
            }
            dp[i * k + curr] = lp[i * k + curr] + best
            back[i * k + curr] = bestPrev
        }
    }
    var bestFinal = 0
    var bestFinalScore = Double.NEGATIVE_INFINITY
    for (j in 0 until k) {
        val score = dp[(n - 1) * k + j]
        if (score > bestFinalScore) {
            bestFinalScore = score
            bestFinal = j
        }
    }
    val chosen = IntArray(n)
    var cursor = bestFinal
    for (i in n - 1 downTo 0) {
        chosen[i] = candBin[i * k + cursor]
        cursor = back[i * k + cursor]
    }

    val out = FloatArray(n)
    if (refine) {
        for (i in 0 until n) {
            val b = chosen[i]
            val lo = max(0, b - refineRadius)
            val hi = min(m, b + refineRadius + 1)
            val base = i * m
            var maxLogp = Double.NEGATIVE_INFINITY
            for (j in lo until hi) if (logp[base + j] > maxLogp) maxLogp = logp[base + j]
            var sumW = 0.0
            var sumOff = 0.0
            for (j in lo until hi) {
                val w = exp(logp[base + j] - maxLogp)
                sumW += w
                sumOff += w * offsSec[j].toDouble()
            }
            val off = sumOff / max(sumW, 1e-12)
            out[i] = (centersSec[i].toDouble() + off).toFloat()
        }
    } else {
        for (i in 0 until n) {
            out[i] = (centersSec[i].toDouble() + offsSec[chosen[i]].toDouble()).toFloat()
        }
    }

    var running = out[0]
    for (i in 1 until n) {
        if (out[i] > running) running = out[i] else out[i] = running
    }
    val minGapF = minGapEff.toFloat()
    for (i in 1 until n) {
        val minAllowed = out[i - 1] + minGapF
        if (out[i] < minAllowed) out[i] = minAllowed
    }
    return out
}

/** Row-wise mean max-posterior confidence used to choose between the two anchors. */
internal fun logitsConfidence(logits: FloatArray, lineCount: Int, offsetCount: Int): Double {
    if (lineCount <= 0) return 0.0
    var total = 0.0
    for (i in 0 until lineCount) {
        val base = i * offsetCount
        var mx = Float.NEGATIVE_INFINITY
        for (j in 0 until offsetCount) {
            val v = logits[base + j]
            if (v > mx) mx = v
        }
        var sum = 0.0
        for (j in 0 until offsetCount) sum += exp(logits[base + j].toDouble() - mx.toDouble())
        total += 1.0 / sum
    }
    return total / lineCount.toDouble()
}
