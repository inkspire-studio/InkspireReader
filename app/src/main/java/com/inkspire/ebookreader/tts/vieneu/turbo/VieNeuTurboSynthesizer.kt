package com.inkspire.ebookreader.tts.vieneu.turbo

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.inkspire.ebookreader.tts.vieneu.SeaG2p
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Random
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt

/**
 * VieNeu-TTS v3 Turbo on ONNX Runtime (the int8 export): phonemes in, 48 kHz speech out. An autoregressive model, so audio
 * comes one codec frame (80 ms) at a time: the 12-layer backbone steps once per frame, then a one-layer acoustic decoder
 * steps once per codebook, each code sampled from its logits, and the MOSS codec turns the frames into samples.
 *
 * This follows the Python package's torch-free engine (`onnx_runtime_lite.py`), with the output heads run by ONNX Runtime
 * ([TurboHeads]) instead of plain loops. Its re-generation of short chunks suspected of babbling is not ported: the chunker
 * merges short chunks, which is where babbling happens.
 *
 * Generating is limited by reading weights from memory, not by arithmetic, so more threads barely help it: on a Galaxy A07
 * the backbone runs as fast on 2 threads as on 8. [generate] and [decode] are separate so that a caller can decode one chunk
 * on another thread, on the cores generation leaves idle, while the next chunk is generated; that is what brings the A07 to
 * real time (RTF 0.95 to 1.0, against 1.1 one after the other). Each handles one chunk at a time; the two may run at once.
 * Loading takes about 3 s and some 400 MB.
 *
 * @param directory where [com.inkspire.ebookreader.tts.vieneu.VieNeuModel] put its files.
 * @param threads ONNX Runtime threads for the backbone.
 * @param smallThreads threads for the per-codebook calls, small enough that waking more threads costs more than it saves.
 * @param codecThreads threads for the codec.
 */
class VieNeuTurboSynthesizer(
    directory: File, threads: Int = 2, smallThreads: Int = 1, codecThreads: Int = 6, seed: Long? = null,
) : Closeable {
    /** Where the time went in the last [generate] and [decode], in milliseconds. */
    data class Timings(
        var prefill: Double = 0.0, var backbone: Double = 0.0, var acoustic: Double = 0.0, var heads: Double = 0.0,
        var sampling: Double = 0.0, var codec: Double = 0.0, var frames: Int = 0, var promptTokens: Int = 0,
    )

    private val env = OrtEnvironment.getEnvironment()
    private val bigOptions = options(threads)
    private val smallOptions = options(smallThreads)
    private val codecOptions = options(codecThreads)
    private val prefill = env.createSession(File(directory, "vieneu_prefill.onnx").path, bigOptions)
    private val decodeStep = env.createSession(File(directory, "vieneu_decode_step.onnx").path, bigOptions)
    private val acoustic = env.createSession(File(directory, "vieneu_acoustic_cached.onnx").path, smallOptions)
    private val codec = env.createSession(File(directory, "moss_audio_tokenizer_decode_full.onnx").path, codecOptions)

    val tokenizer = TurboTokenizer(File(directory, "tokenizer.json").readText())

    private val layers: Int
    private val audioPad: Int
    private val promptStart: Int
    private val promptEnd: Int
    private val speechStart: Int
    private val speechEnd: Int
    private val refSlot: Int
    private val style: Int

    /** Text embeddings, vocabulary x [HIDDEN], memory-mapped from the downloaded archive. */
    private val textEmbeddings: FloatBuffer

    /** Codebook embeddings, [CODEBOOKS] x [AUDIO_VOCAB] x [HIDDEN], memory-mapped likewise. */
    private val audioEmbeddings: FloatBuffer
    private val xvecWeight: FloatBuffer
    private val xvecBias: FloatBuffer
    private val xvecNormWeight: FloatBuffer
    private val xvecNormBias: FloatBuffer
    private val xvecEps: Float
    private val heads: TurboHeads
    private val random = seed?.let { Random(it) } ?: Random()

    val timings = Timings()

    init {
        val c = JSONObject(File(directory, "config.json").readText())
        check(c.getInt("n_vq") == CODEBOOKS && c.getInt("hidden_size") == HIDDEN) { "unexpected Turbo config" }
        layers = c.getInt("num_hidden_layers")
        audioPad = c.getInt("audio_pad_token_id")
        promptStart = c.getInt("text_prompt_start_token_id")
        promptEnd = c.getInt("text_prompt_end_token_id")
        speechStart = c.getInt("speech_generation_start_token_id")
        speechEnd = c.getInt("speech_generation_end_token_id")
        refSlot = c.getInt("audio_ref_slot_token_id")
        style = c.optInt("default_style_token_id", 16)
        val archive = NpzArchive(File(directory, "vieneu_v3_heads.npz"))
        val text = archive["text_emb"]
        val audio = archive["audio_emb"]
        check(audio.shape.contentEquals(intArrayOf(CODEBOOKS, AUDIO_VOCAB, HIDDEN))) { "unexpected Turbo embeddings" }
        textEmbeddings = text.values
        audioEmbeddings = audio.values
        xvecWeight = archive["xvec_w"].values
        xvecBias = archive["xvec_b"].values
        xvecNormWeight = archive["xvec_ln_w"].values
        xvecNormBias = archive["xvec_ln_b"].values
        xvecEps = archive["xvec_ln_eps"].values[0]
        heads = TurboHeads(env, audioEmbeddings, CODEBOOKS, AUDIO_VOCAB, textEmbeddings, text.shape[0], HIDDEN, smallOptions)
    }

    /** The voice's x-vector projected into the model, added to every input row: Linear then LayerNorm. */
    fun anchor(voice: VieNeuTurboVoice): FloatArray {
        val dim = voice.speaker.size
        val v = FloatArray(HIDDEN) { r ->
            var sum = xvecBias[r].toDouble()
            for (k in 0 until dim) sum += xvecWeight[r * dim + k] * voice.speaker[k]
            sum.toFloat()
        }
        val mean = v.average()
        val variance = v.sumOf { (it - mean) * (it - mean) } / HIDDEN
        val scale = 1.0 / sqrt(variance + xvecEps)
        return FloatArray(HIDDEN) { i -> ((v[i] - mean) * scale * xvecNormWeight[i] + xvecNormBias[i]).toFloat() }
    }

    /**
     * The codec frames for [phonemes] (from [SeaG2p.phonemize]) in [voice], whose [anchor] is [anchor]: each [CODEBOOKS]
     * codes, 80 ms of speech. Empty when [isCancelled] turned true, which is checked once per frame.
     */
    fun generate(
        phonemes: String, voice: VieNeuTurboVoice, anchor: FloatArray, temperature: Float = TEMPERATURE,
        isCancelled: () -> Boolean = { false },
    ): List<IntArray> {
        timings.apply { prefill = 0.0; backbone = 0.0; acoustic = 0.0; heads = 0.0; sampling = 0.0 }
        val ids = tokenizer.encode(phonemes)
        val textIds = intArrayOf(style, promptStart) + ids + intArrayOf(promptEnd)
        val promptLength = textIds.size + voice.codes.size
        timings.promptTokens = promptLength
        val prompt = FloatArray(promptLength * HIDDEN)
        for ((row, id) in textIds.withIndex()) embedRow(prompt, row, id, null, anchor)
        for ((f, codes) in voice.codes.withIndex()) embedRow(prompt, textIds.size + f, refSlot, codes, anchor)

        val maxFrames = min(MAX_FRAMES, maxExpectedFrames(phonemes))
        val history = Array(CODEBOOKS) { RepetitionWindow() }
        val frames = ArrayList<IntArray>()
        var t0 = System.nanoTime()
        var cache: OrtSession.Result =
            run(prefill, "inputs_embeds" to floats(prompt, longArrayOf(1, promptLength.toLong(), HIDDEN.toLong())))
        timings.prefill = ms(t0)
        try {
            var h = lastRow((cache["hidden"].get() as OnnxTensor).floatBuffer)
            for (t in 0 until maxFrames) {
                if (isCancelled()) return emptyList()
                val (codes, eos) = acousticFrame(h, temperature, history)
                frames += codes
                if (eos) break
                val step = FloatArray(HIDDEN)
                embedRow(step, 0, speechStart, codes, anchor)
                t0 = System.nanoTime()
                val inputs = HashMap<String, OnnxTensor>()
                inputs["inputs_embeds"] = floats(step, longArrayOf(1, 1, HIDDEN.toLong()))
                inputs["position_ids"] = longs(longArrayOf((promptLength + t).toLong()), longArrayOf(1, 1))
                // The key and value cache passes from one step's outputs to the next step's inputs without a copy.
                for (i in 0 until layers) {
                    inputs["past_k_$i"] = cache["present_k_$i"].get() as OnnxTensor
                    inputs["past_v_$i"] = cache["present_v_$i"].get() as OnnxTensor
                }
                val next = try {
                    decodeStep.run(inputs)
                } finally {
                    inputs["inputs_embeds"]?.close()
                    inputs["position_ids"]?.close()
                }
                cache.close()
                cache = next
                h = (cache["hidden"].get() as OnnxTensor).floatBuffer.let { b -> FloatArray(HIDDEN).also { b.get(it) } }
                timings.backbone += ms(t0)
            }
        } finally {
            cache.close()
        }
        timings.frames = frames.size
        return frames
    }

    /** Samples at [SAMPLE_RATE] for [frames] from [generate]: the MOSS codec over all of them at once, stereo averaged to mono. */
    fun decode(frames: List<IntArray>): FloatArray {
        if (frames.isEmpty()) return FloatArray(0)
        val t0 = System.nanoTime()
        val codes = IntArray(frames.size * CODEBOOKS)
        for ((f, frame) in frames.withIndex()) frame.copyInto(codes, f * CODEBOOKS)
        val inputs = mapOf(
            "audio_codes" to OnnxTensor.createTensor(env, IntBuffer.wrap(codes), longArrayOf(1, frames.size.toLong(), CODEBOOKS.toLong())),
            "audio_code_lengths" to OnnxTensor.createTensor(env, IntBuffer.wrap(intArrayOf(frames.size)), longArrayOf(1)),
        )
        try {
            return codec.run(inputs).use { r ->
                val tensor = r[0] as OnnxTensor
                val (_, channels, length) = tensor.info.shape.map { it.toInt() }
                val audio = tensor.floatBuffer
                FloatArray(length) { i ->
                    var sum = 0f
                    for (c in 0 until channels) sum += audio[c * length + i]
                    (sum / channels).coerceIn(-1f, 1f)
                }
            }
        } finally {
            inputs.values.forEach { it.close() }
            timings.codec = ms(t0)
        }
    }

    /** One frame: the acoustic decoder over [CODEBOOKS] codes from the backbone's [h], and whether speech ends here. */
    private fun acousticFrame(h: FloatArray, temperature: Float, history: Array<RepetitionWindow>): Pair<IntArray, Boolean> {
        val codes = IntArray(CODEBOOKS)
        val first = FloatArray(2 * HIDDEN)
        h.copyInto(first)
        readRow(textEmbeddings, speechStart * HIDDEN, first, HIDDEN)
        var t0 = System.nanoTime()
        var cache = run(
            acoustic,
            "token_emb" to floats(first, longArrayOf(1, 2, HIDDEN.toLong())),
            "position_ids" to longs(longArrayOf(0, 1), longArrayOf(1, 2)),
            "past_k_0" to floats(FloatArray(0), EMPTY_PAST), "past_v_0" to floats(FloatArray(0), EMPTY_PAST),
        )
        timings.acoustic += ms(t0)
        try {
            val hidden = (cache["hidden"].get() as OnnxTensor).floatBuffer
            val slot0 = FloatArray(HIDDEN).also { hidden.get(it) }
            val slot1 = FloatArray(HIDDEN).also { hidden.get(it) }
            codes[0] = sample(head(0, slot1), temperature, history[0])
            val emb = FloatArray(HIDDEN)
            for (ch in 1 until CODEBOOKS) {
                readRow(audioEmbeddings, audioRow(ch - 1, codes[ch - 1]), emb, 0)
                t0 = System.nanoTime()
                val inputs = mapOf(
                    "token_emb" to floats(emb, longArrayOf(1, 1, HIDDEN.toLong())),
                    "position_ids" to longs(longArrayOf((ch + 1).toLong()), longArrayOf(1, 1)),
                    "past_k_0" to cache["present_k_0"].get() as OnnxTensor,
                    "past_v_0" to cache["present_v_0"].get() as OnnxTensor,
                )
                val next = try {
                    acoustic.run(inputs)
                } finally {
                    inputs["token_emb"]?.close()
                    inputs["position_ids"]?.close()
                }
                cache.close()
                cache = next
                timings.acoustic += ms(t0)
                val out = (cache["hidden"].get() as OnnxTensor).floatBuffer.let { b -> FloatArray(HIDDEN).also { b.get(it) } }
                codes[ch] = sample(head(ch, out), temperature, history[ch])
            }
            t0 = System.nanoTime()
            val text = heads.text(slot0)
            timings.heads += ms(t0)
            var best = 0
            for (i in text.indices) if (text[i] > text[best]) best = i
            return codes to (best == speechEnd)
        } finally {
            cache.close()
        }
    }

    private fun head(ch: Int, vector: FloatArray): FloatArray {
        val t0 = System.nanoTime()
        return heads.audio(ch, vector).also { timings.heads += ms(t0) }
    }

    /**
     * Repetition penalty over the codes of the last [REPETITION_WINDOW] frames, then temperature, top-k and top-p, as the
     * Python engine samples. A [temperature] of 0 takes the most likely code.
     */
    private fun sample(logits: FloatArray, temperature: Float, history: RepetitionWindow): Int {
        val t0 = System.nanoTime()
        for (code in history.codes()) {
            val v = logits[code]
            logits[code] = if (v < 0) v * REPETITION_PENALTY else v / REPETITION_PENALTY
        }
        val chosen = if (temperature <= 0f) {
            logits.indices.maxBy { logits[it] }
        } else {
            val candidates = topK(logits, TOP_K)
            val top = logits[candidates[0]] / temperature
            val p = DoubleArray(candidates.size) { exp((logits[candidates[it]] / temperature - top).toDouble()) }
            val sum = p.sum()
            var cumulative = 0.0
            for (i in p.indices) {
                p[i] /= sum
                if (cumulative >= TOP_P) p[i] = 0.0 else cumulative += p[i]
            }
            var r = random.nextDouble() * p.sum()
            var pick = candidates.last()
            for (i in p.indices) {
                r -= p[i]
                if (r <= 0 && p[i] > 0) {
                    pick = candidates[i]
                    break
                }
            }
            pick
        }
        history.add(chosen)
        timings.sampling += ms(t0)
        return chosen
    }

    /** Indices of the [k] largest [values], largest first, by insertion into a small sorted array: k is 25 of 1024. */
    private fun topK(values: FloatArray, k: Int): IntArray {
        val best = IntArray(k)
        var n = 0
        for (i in values.indices) {
            val v = values[i]
            if (n == k && v <= values[best[k - 1]]) continue
            var j = if (n < k) n++ else k - 1
            while (j > 0 && values[best[j - 1]] < v) {
                best[j] = best[j - 1]
                j--
            }
            best[j] = i
        }
        return if (n == k) best else best.copyOf(n)
    }

    /** Writes into row [row] of [out] the embedding of text token [text], plus the codes' embeddings when given, plus [anchor]. */
    private fun embedRow(out: FloatArray, row: Int, text: Int, codes: IntArray?, anchor: FloatArray) {
        val o = row * HIDDEN
        readRow(textEmbeddings, text * HIDDEN, out, o)
        for (i in 0 until HIDDEN) out[o + i] += anchor[i]
        if (codes == null) return
        val emb = FloatArray(HIDDEN)
        for (ch in 0 until CODEBOOKS) {
            val code = codes[ch]
            if (code == audioPad) continue
            readRow(audioEmbeddings, audioRow(ch, code), emb, 0)
            for (i in 0 until HIDDEN) out[o + i] += emb[i]
        }
    }

    /** Copies the [HIDDEN] floats at [from] in [table] into [out] at [at]. */
    private fun readRow(table: FloatBuffer, from: Int, out: FloatArray, at: Int) {
        val reader = table.duplicate()
        reader.position(from)
        reader.get(out, at, HIDDEN)
    }

    private fun audioRow(ch: Int, code: Int) = (ch * AUDIO_VOCAB + code) * HIDDEN

    private fun lastRow(buffer: FloatBuffer): FloatArray {
        val out = FloatArray(HIDDEN)
        buffer.position(buffer.limit() - HIDDEN)
        buffer.get(out)
        return out
    }

    /** Runs [session] on [inputs] and returns the whole result, which the caller closes; the inputs are closed here. */
    private fun run(session: OrtSession, vararg inputs: Pair<String, OnnxTensor>): OrtSession.Result {
        val map = inputs.toMap()
        try {
            return session.run(map)
        } finally {
            map.values.forEach { it.close() }
        }
    }

    private fun floats(data: FloatArray, shape: LongArray) = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
    private fun longs(data: LongArray, shape: LongArray) = OnnxTensor.createTensor(env, LongBuffer.wrap(data), shape)
    private fun ms(since: Long) = (System.nanoTime() - since) / 1e6

    private fun options(threads: Int) = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setInterOpNumThreads(1)
        setIntraOpNumThreads(threads.coerceIn(1, 8))
        // Idle threads sleep instead of spinning: spinning made no difference to speed, only to battery.
        addConfigEntry("session.intra_op.allow_spinning", "0")
    }

    override fun close() {
        listOf(prefill, decodeStep, acoustic, codec).forEach { it.close() }
        heads.close()
        bigOptions.close()
        smallOptions.close()
        codecOptions.close()
    }

    /** The codes of one codebook in the last [REPETITION_WINDOW] frames, with how often each occurs. */
    private class RepetitionWindow {
        private val order = ArrayDeque<Int>()
        private val counts = HashMap<Int, Int>()

        fun codes(): Set<Int> = counts.keys

        fun add(code: Int) {
            counts[code] = (counts[code] ?: 0) + 1
            order.addLast(code)
            if (order.size > REPETITION_WINDOW) {
                val old = order.removeFirst()
                val n = counts.getValue(old)
                if (n <= 1) counts.remove(old) else counts[old] = n - 1
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        const val CODEBOOKS = 16
        private const val HIDDEN = 768
        private const val AUDIO_VOCAB = 1024
        private val EMPTY_PAST = longArrayOf(1, 8, 0, 96)

        private const val TEMPERATURE = 0.8f
        private const val TOP_K = 25
        private const val TOP_P = 0.95
        private const val REPETITION_PENALTY = 1.2f

        /** Frames: about 5 s. Long enough to break a local loop, short enough not to penalize a vowel that has ended. */
        private const val REPETITION_WINDOW = 64

        /** The Python engine's ceiling of 300 frames (24 s); [maxExpectedFrames] is usually lower. */
        private const val MAX_FRAMES = 300

        private val MARKUP = Regex("<\\|emotion_\\d+\\|>|</?en>")
        private const val IPA_VOWELS = "aeiouyæɐɑɒɔəɘɛɜɤɯɵøœʉʊʌɪɨɚɝᵻᵿ"

        /**
         * The most frames a chunk with these phonemes can reasonably need, as the Python engine computes it, so that a stop
         * token the model misses on a short chunk does not let it ramble on: two frames per phoneme plus 24, and for up to
         * four syllables at most 13 frames plus 5 per extra syllable.
         */
        fun maxExpectedFrames(phonemes: String): Int {
            val stripped = MARKUP.replace(phonemes, "")
            var cap = 24 + ceil(2.0 * stripped.length).toInt()
            if ("<|emotion_" !in phonemes) {
                val syllables = maxOf(1, syllableCount(stripped))
                if (syllables <= 4 && stripped.length <= 24 * syllables) cap = min(cap, 13 + 5 * (syllables - 1))
            }
            return cap
        }

        /**
         * Syllables in sea-g2p phonemes: one per Vietnamese word, whose single stress mark comes before its vowels; vowel
         * groups for English words, where a stress mark after a vowel group starts a new syllable.
         */
        internal fun syllableCount(stripped: String): Int {
            var total = 0
            for (token in stripped.split(Regex("\\s+"))) {
                var groups = 0
                var inVowel = false
                var consonantSeen = true
                for (ch in token) {
                    when {
                        ch in IPA_VOWELS -> {
                            if (!inVowel && consonantSeen) groups++
                            inVowel = true
                            consonantSeen = false
                        }
                        ch in "ːˈˌ" || ch.isDigit() -> {
                            if ((ch == 'ˈ' || ch == 'ˌ') && groups > 0) {
                                inVowel = false
                                consonantSeen = true
                            } else {
                                inVowel = false
                            }
                        }
                        else -> {
                            inVowel = false
                            consonantSeen = true
                        }
                    }
                }
                if (token.any { it.isLetter() }) total += maxOf(1, groups)
            }
            return total
        }
    }
}
