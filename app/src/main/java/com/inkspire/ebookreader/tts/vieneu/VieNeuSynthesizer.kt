package com.inkspire.ebookreader.tts.vieneu

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * VieNeu-TTS v3 Nano on ONNX Runtime: phonemes in, 24 kHz speech out. A flow-matching model, so a whole chunk is generated
 * at once, in [STEPS] passes of the vector estimator, each run twice for classifier-free guidance.
 *
 * This is the same loop as the Python engine, and on the same starting noise it gives the same samples. Loading takes about
 * 2 s and some 300 MB of memory; generating is slower than real time only on a weak phone (RTF 0.74 on a Galaxy A07), so
 * the caller generates one chunk ahead of playback. Not thread-safe: one chunk at a time.
 *
 * @param directory where [VieNeuModel] put its files.
 * @param nullVoice the voice guidance compares against, [VieNeuVoice.nullVoice].
 */
class VieNeuSynthesizer(directory: File, private val nullVoice: VieNeuVoice) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setInterOpNumThreads(1)
        // Every core: on the A07, 8 threads ran at RTF 0.74 against 0.90 for 4. Spinning made no difference, so idle
        // threads sleep instead of burning battery.
        setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(1, 8))
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }
    private val textEncoder = env.createSession(File(directory, VieNeuModel.TEXT_ENCODER).path, options)
    private val durationPredictor = env.createSession(File(directory, VieNeuModel.DURATION_PREDICTOR).path, options)
    private val vectorEstimator = env.createSession(File(directory, VieNeuModel.VECTOR_ESTIMATOR).path, options)
    private val decoder = env.createSession(File(directory, VieNeuModel.CODEC_DECODER).path, options)

    private val vocab: Map<Char, Long>
    private val bos: Long
    private val eos: Long

    /** Frames of the flow model per second of audio. */
    private val framesPerSecond: Double

    private val nullContext: FloatArray
    private val nullContextShape: LongArray
    private val random = Random()

    init {
        val config = JSONObject(File(directory, VieNeuModel.CONFIG).readText())
        val vocabJson = config.getJSONObject("vocab")
        vocab = vocabJson.keys().asSequence().filter { it.length == 1 }.associate { it[0] to vocabJson.getLong(it) }
        bos = config.getLong("bos_id")
        eos = config.getLong("eos_id")
        framesPerSecond = config.optDouble("flow_fps", SAMPLE_RATE / 256.0 / 6)
        val (context, shape) = encodeText(longArrayOf(bos, eos), nullVoice)
        nullContext = context
        nullContextShape = shape
    }

    /**
     * Speaks [phonemes] (from [SeaG2p.phonemize]) in [voice]. [speed] above 1 speaks faster. Returns trimmed, faded samples
     * at [SAMPLE_RATE], or an empty array when no phoneme is known to the model or [isCancelled] turned true, which is checked
     * between steps so that stopping does not wait for a whole chunk.
     */
    fun synthesize(phonemes: String, voice: VieNeuVoice, speed: Float, isCancelled: () -> Boolean = { false }): FloatArray {
        val ids = encodePhonemes(phonemes)
        if (ids.size <= 2) return FloatArray(0)
        val (context, contextShape) = encodeText(ids, voice)
        val mask = Array(1) { BooleanArray(ids.size) { true } }
        val logSeconds = run(
            durationPredictor,
            "ctx" to floats(context, contextShape), "ctx_mask" to OnnxTensor.createTensor(env, mask),
            "spk" to floats(voice.speaker, SPEAKER_SHAPE),
        )[0]
        val seconds = min(exp(logSeconds.toDouble()) / max(speed.toDouble(), 1e-3), MAX_CHUNK_SECONDS)
        val frames = max(MIN_FRAMES, (seconds * framesPerSecond).roundToInt())

        val xShape = longArrayOf(1, LATENT_CHANNELS.toLong(), frames.toLong())
        var x = FloatArray(LATENT_CHANNELS * frames) { random.nextGaussian().toFloat() }
        val nullMask = Array(1) { BooleanArray(2) { true } }
        for (step in 0 until STEPS) {
            if (isCancelled()) return FloatArray(0)
            val t = step.toFloat() / STEPS
            val dt = (step + 1).toFloat() / STEPS - t
            val conditioned = run(
                vectorEstimator,
                "x" to floats(x, xShape), "t" to floats(floatArrayOf(t), T_SHAPE),
                "ctx" to floats(context, contextShape), "ctx_mask" to OnnxTensor.createTensor(env, mask),
                "spk" to floats(voice.speaker, SPEAKER_SHAPE), "style" to floats(voice.style, STYLE_SHAPE),
            )
            val unconditioned = run(
                vectorEstimator,
                "x" to floats(x, xShape), "t" to floats(floatArrayOf(t), T_SHAPE),
                "ctx" to floats(nullContext, nullContextShape), "ctx_mask" to OnnxTensor.createTensor(env, nullMask),
                "spk" to floats(nullVoice.speaker, SPEAKER_SHAPE), "style" to floats(nullVoice.style, STYLE_SHAPE),
            )
            x = FloatArray(x.size) { i ->
                x[i] + dt * (unconditioned[i] + GUIDANCE * (conditioned[i] - unconditioned[i]))
            }
        }
        val wav = run(decoder, "x" to floats(x, xShape))
        for (i in wav.indices) wav[i] = wav[i].coerceIn(-1f, 1f)
        return VieNeuAudio.trimAndFade(wav, SAMPLE_RATE)
    }

    /** Phoneme string to token ids between BOS and EOS. Characters outside the model's vocabulary are dropped. */
    private fun encodePhonemes(phonemes: String): LongArray {
        val ids = ArrayList<Long>(phonemes.length + 2)
        ids += bos
        for (c in phonemes) vocab[c]?.let { ids += it }
        ids += eos
        return ids.toLongArray()
    }

    private fun encodeText(ids: LongArray, voice: VieNeuVoice): Pair<FloatArray, LongArray> {
        val inputs = mapOf(
            "ids" to OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong())),
            "style" to floats(voice.style, STYLE_SHAPE),
        )
        try {
            return textEncoder.run(inputs).use { result ->
                val tensor = result[0] as OnnxTensor
                tensor.floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } } to tensor.info.shape
            }
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    /** Runs [session] on [inputs] and returns its first output, closing every tensor either way. */
    private fun run(session: OrtSession, vararg inputs: Pair<String, OnnxTensor>): FloatArray {
        val map = inputs.toMap()
        try {
            return session.run(map).use { result ->
                (result[0] as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
            }
        } finally {
            map.values.forEach { it.close() }
        }
    }

    private fun floats(data: FloatArray, shape: LongArray) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    override fun close() {
        listOf(textEncoder, durationPredictor, vectorEstimator, decoder).forEach { it.close() }
        options.close()
    }

    companion object {
        const val SAMPLE_RATE = 24_000

        /** Euler steps of the flow. 16 is the model's default; 8 is twice as fast and audibly rougher. */
        private const val STEPS = 16
        private const val GUIDANCE = 3f

        /** The model was trained on clips of at most 15 s; asked for longer it drifts. */
        private const val MAX_CHUNK_SECONDS = 15.0
        private const val MIN_FRAMES = 2
        private const val LATENT_CHANNELS = 144
        private val SPEAKER_SHAPE = longArrayOf(1, VieNeuVoice.SPEAKER_SIZE.toLong())
        private val STYLE_SHAPE = longArrayOf(1, VieNeuVoice.STYLE_ROWS.toLong(), VieNeuVoice.STYLE_WIDTH.toLong())
        private val T_SHAPE = longArrayOf(1)
    }
}
