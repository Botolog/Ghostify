package xyz.botolog.ghostify.lyrics

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber
import xyz.botolog.ghostify.python.FfmpegLocator
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.min

/** Turns a local audio file and its timed lyrics into corrected, aligned LRC text. */
interface LyricsAlignmentEngine {
    suspend fun align(audioPath: String, lyrics: String): String
}

/**
 * On-device implementation of [LyricsAlignmentEngine].
 *
 * The audio is decoded by the bundled ffmpeg into 16 kHz mono floats, turned into the model's
 * log-mel front-end, and passed through the exported non-rigid encoder + refiner ensemble with
 * ONNX Runtime. The ONNX sessions are created once and reused across songs.
 */
class OnDeviceLyricsAligner(private val context: Context) : LyricsAlignmentEngine {

    private val modelLock = Any()
    @Volatile
    private var models: AlignmentModels? = null

    override suspend fun align(audioPath: String, lyrics: String): String {
        val entries = parseAlignmentLyrics(lyrics)
        if (entries.isEmpty()) throw IllegalArgumentException("No timed lyric lines to align")
        val samples = withContext(Dispatchers.IO) { decodeAudio(audioPath) }
        return withContext(Dispatchers.Default) {
            val loaded = ensureModels()
            synchronized(modelLock) {
                runAlignment(loaded, samples, entries)
            }
        }
    }

    private fun ensureModels(): AlignmentModels {
        models?.let { return it }
        return synchronized(modelLock) {
            models ?: createModels().also { models = it }
        }
    }

    private fun createModels(): AlignmentModels {
        val started = System.nanoTime()
        val encoderBytes = readAsset(ENCODER_ASSET)
        val refinerBytes = readAsset(REFINER_ASSET)
        val meta = parseMeta(String(readAsset(META_ASSET), Charsets.UTF_8))
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        try {
            val threads = min(4, max(1, Runtime.getRuntime().availableProcessors()))
            options.setIntraOpNumThreads(threads)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            val encoder = env.createSession(encoderBytes, options)
            val refiner = try {
                env.createSession(refinerBytes, options)
            } catch (e: Exception) {
                encoder.close()
                throw e
            }
            Timber.i(
                "OnDeviceLyricsAligner: models loaded in %d ms (threads=%d)",
                (System.nanoTime() - started) / 1_000_000,
                threads,
            )
            return AlignmentModels(env, encoder, refiner, meta)
        } finally {
            options.close()
        }
    }

    private fun readAsset(name: String): ByteArray =
        context.assets.open(name).use { it.readBytes() }

    private fun parseMeta(jsonText: String): AlignmentMeta {
        val json = JSONObject(jsonText)
        val vocabJson = json.getJSONObject("vocab")
        val vocab = HashMap<String, Int>(vocabJson.length())
        val keys = vocabJson.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            vocab[key] = vocabJson.getInt(key)
        }
        return AlignmentMeta(
            vocab = vocab,
            windowSec = json.optDouble("window_sec", 25.0),
            audioDim = json.optInt("audio_dim", 168),
            nNum = json.optInt("n_num", ALIGN_NUM_FEATS),
            extendedFeatures = json.optBoolean("extended_features", false),
        )
    }

    private fun decodeAudio(audioPath: String): FloatArray {
        val file = File(audioPath)
        if (!file.isFile) throw FileNotFoundException("Audio file not found: $audioPath")
        val ffmpeg = FfmpegLocator.ensureExecutable(context)
        val process = ProcessBuilder(
            ffmpeg.absolutePath,
            "-v", "error",
            "-nostdin",
            "-i", file.absolutePath,
            "-vn",
            "-f", "f32le",
            "-ac", "1",
            "-ar", ALIGN_SAMPLE_RATE.toString(),
            "-",
        ).redirectErrorStream(false).start()
        // Drain stderr concurrently so a verbose failure can't deadlock the stdout pipe, and
        // keep it out of the raw float stream.
        val errorRef = java.util.concurrent.atomic.AtomicReference(ByteArray(0))
        val errorDrain = Thread {
            errorRef.set(process.errorStream.use { it.readBytes() })
        }.apply {
            isDaemon = true
            name = "lyrics-align-ffmpeg-stderr"
            start()
        }
        val output = process.inputStream.use { it.readBytes() }
        val exit = process.waitFor()
        errorDrain.join(1_000L)
        if (exit != 0) {
            val message = String(errorRef.get(), Charsets.UTF_8).take(500)
            throw IOException("ffmpeg failed ($exit): $message")
        }
        val sampleCount = output.size / 4
        if (sampleCount <= 0) throw IOException("ffmpeg produced no audio for $audioPath")
        val buffer = ByteBuffer.wrap(output).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val samples = FloatArray(sampleCount)
        buffer.get(samples)
        return samples
    }

    private fun runAlignment(
        models: AlignmentModels,
        samples: FloatArray,
        entries: List<AlignmentLyric>,
    ): String {
        val started = System.nanoTime()
        val meta = models.meta
        val env = models.env
        val spectrogram = waveformToLogMel(samples)
        val filtered = medianFilterLogmel(spectrogram, width = 5)
        val melNorm = normalizeMel(filtered)

        val encoderResult = runEncoder(models, env, melNorm, filtered.frames)
        val t25 = encoderResult.t25
        val features: FloatArray
        if (meta.audioDim == 232) {
            val featDim = encoderResult.featureDim
            val expected = featDim + ALIGN_N_MELS
            require(expected == meta.audioDim) {
                "Encoder feature dimension $featDim does not match meta audio_dim=${meta.audioDim}"
            }
            features = FloatArray(t25 * meta.audioDim)
            for (t in 0 until t25) {
                val srcFeat = t * featDim
                val srcMel = t * ALIGN_N_MELS
                val dst = t * meta.audioDim
                System.arraycopy(encoderResult.features, srcFeat, features, dst, featDim)
                System.arraycopy(encoderResult.mel25, srcMel, features, dst + featDim, ALIGN_N_MELS)
            }
        } else {
            features = encoderResult.features
        }

        val sortedEntries = entries.sortedBy { it.startSec }
        val nLines = sortedEntries.size
        val duration = max(0.5, t25 / 25.0)
        val firstRough = sortedEntries[0].startSec
        val p0 = rigidFirstLinePlacement(encoderResult.activity, sortedEntries) ?: firstRough
        val rRel = FloatArray(nLines)
        var runningRel = 0f
        for (i in 0 until nLines) {
            val rel = (sortedEntries[i].startSec - firstRough).toFloat()
            runningRel = max(max(0f, rel), runningRel)
            rRel[i] = runningRel
        }
        val texts = sortedEntries.map { it.text }
        val encoding = encodeTexts(texts, meta.vocab)

        val centersA = FloatArray(nLines) { (p0 + rRel[it].toDouble()).toFloat() }
        val centersB = FloatArray(nLines) { (firstRough + rRel[it].toDouble()).toFloat() }
        val numA = buildLineNumeric(rRel, texts, centersA, duration.toFloat(), meta.extendedFeatures)
        val numB = buildLineNumeric(rRel, texts, centersB, duration.toFloat(), meta.extendedFeatures)

        val refinerOutput = runRefiner(
            models = models,
            env = env,
            audioFeats = features,
            t25 = t25,
            encoding = encoding,
            numA = numA,
            centersA = centersA,
            numB = numB,
            centersB = centersB,
        )

        val halfW = (meta.windowSec * ALIGN_FPS).roundToInt()
        val offsetCount = 2 * halfW + 1
        val offsSec = FloatArray(offsetCount) { i -> ((i - halfW) / ALIGN_FPS).toFloat() }

        val confA = logitsConfidence(refinerOutput.logitsA, nLines, offsetCount)
        val confB = logitsConfidence(refinerOutput.logitsB, nLines, offsetCount)
        val useA = confA >= confB
        val chosenLogits = if (useA) refinerOutput.logitsA else refinerOutput.logitsB
        val chosenCenters = if (useA) centersA else centersB
        val predicted = localViterbi(
            logits = chosenLogits,
            lineCount = nLines,
            offsetCount = offsetCount,
            centersSec = chosenCenters,
            roughRelSec = rRel,
            offsSec = offsSec,
            topk = 16,
            alpha = 0.25,
            tauGap = 0.3,
            minGapSec = 0.02,
            refine = true,
            refineRadius = 4,
        )
        val maxTime = duration.toFloat()
        for (i in predicted.indices) predicted[i] = predicted[i].coerceIn(0f, maxTime)

        Timber.i(
            "OnDeviceLyricsAligner: aligned lines=%d anchor=%s p0=%.3fs rough0=%.3fs conf=%.4f/%.4f duration=%.1fs elapsed=%dms",
            nLines,
            if (useA) "p0" else "rough",
            p0,
            firstRough,
            confA,
            confB,
            duration,
            (System.nanoTime() - started) / 1_000_000,
        )
        return formatAlignedLyrics(predicted, sortedEntries)
    }

    private class EncoderResult(
        val t25: Int,
        val featureDim: Int,
        val features: FloatArray,
        val activity: FloatArray,
        val mel25: FloatArray,
    )

    private fun runEncoder(
        models: AlignmentModels,
        env: OrtEnvironment,
        melNorm: FloatArray,
        frames: Int,
    ): EncoderResult {
        val input = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(melNorm),
            longArrayOf(1L, 1L, ALIGN_N_MELS.toLong(), frames.toLong()),
        )
        try {
            val result = models.encoder.run(mapOf("mel" to input))
            try {
                val featureTensor = result.get(0) as OnnxTensor
                val activityTensor = result.get(1) as OnnxTensor
                val mel25Tensor = result.get(2) as OnnxTensor
                val featureShape = featureTensor.info.shape
                val t25 = featureShape[0].toInt()
                val featureDim = featureShape[1].toInt()
                val features = readFloats(featureTensor)
                val activity = readFloats(activityTensor)
                val mel25 = readFloats(mel25Tensor)
                return EncoderResult(t25, featureDim, features, activity, mel25)
            } finally {
                result.close()
            }
        } finally {
            input.close()
        }
    }

    private fun runRefiner(
        models: AlignmentModels,
        env: OrtEnvironment,
        audioFeats: FloatArray,
        t25: Int,
        encoding: TextEncoding,
        numA: FloatArray,
        centersA: FloatArray,
        numB: FloatArray,
        centersB: FloatArray,
    ): RefinerOutput {
        val n = encoding.lineCount
        val nNum = models.meta.nNum
        val tensors = ArrayList<OnnxTensor>(7)
        try {
            fun add(tensor: OnnxTensor): OnnxTensor {
                tensors.add(tensor)
                return tensor
            }
            val audioTensor = add(
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(audioFeats),
                    longArrayOf(t25.toLong(), models.meta.audioDim.toLong()),
                ),
            )
            val idsTensor = add(
                OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(encoding.ids),
                    longArrayOf(n.toLong(), ALIGN_MAX_CHARS.toLong()),
                ),
            )
            val maskTensor = add(
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(encoding.mask),
                    longArrayOf(n.toLong(), ALIGN_MAX_CHARS.toLong()),
                ),
            )
            val numATensor = add(
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(numA),
                    longArrayOf(n.toLong(), nNum.toLong()),
                ),
            )
            val centersATensor = add(
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(centersA),
                    longArrayOf(n.toLong()),
                ),
            )
            val numBTensor = add(
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(numB),
                    longArrayOf(n.toLong(), nNum.toLong()),
                ),
            )
            val centersBTensor = add(
                OnnxTensor.createTensor(
                    env,
                    FloatBuffer.wrap(centersB),
                    longArrayOf(n.toLong()),
                ),
            )
            val result = models.refiner.run(
                mapOf(
                    "audio_feats" to audioTensor,
                    "line_ids" to idsTensor,
                    "line_mask" to maskTensor,
                    "line_num_a" to numATensor,
                    "centers_a" to centersATensor,
                    "line_num_b" to numBTensor,
                    "centers_b" to centersBTensor,
                ),
            )
            try {
                val logitsA = readFloats(result.get(0) as OnnxTensor)
                val logitsB = readFloats(result.get(1) as OnnxTensor)
                return RefinerOutput(logitsA, logitsB)
            } finally {
                result.close()
            }
        } finally {
            for (tensor in tensors) {
                try {
                    tensor.close()
                } catch (_: Exception) {
                    // Best-effort cleanup; closing the session later frees any remainder.
                }
            }
        }
    }

    private class RefinerOutput(val logitsA: FloatArray, val logitsB: FloatArray)

    private fun readFloats(tensor: OnnxTensor): FloatArray {
        val count = tensor.info.numElements.toInt()
        val out = FloatArray(count)
        val buffer = tensor.floatBuffer
        buffer.rewind()
        buffer.get(out)
        return out
    }

    private class AlignmentMeta(
        val vocab: Map<String, Int>,
        val windowSec: Double,
        val audioDim: Int,
        val nNum: Int,
        val extendedFeatures: Boolean,
    )

    private class AlignmentModels(
        val env: OrtEnvironment,
        val encoder: OrtSession,
        val refiner: OrtSession,
        val meta: AlignmentMeta,
    )

    private companion object {
        const val ASSET_DIR = "lyrics_aligner"
        const val ENCODER_ASSET = "$ASSET_DIR/nonrigid_encoder_fp32.onnx"
        const val REFINER_ASSET = "$ASSET_DIR/nonrigid_refiner_ensemble_fp32.onnx"
        const val META_ASSET = "$ASSET_DIR/nonrigid_meta.json"
    }
}
