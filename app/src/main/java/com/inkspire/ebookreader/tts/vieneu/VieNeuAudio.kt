package com.inkspire.ebookreader.tts.vieneu

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The edge handling VieNeu-TTS applies to each generated chunk, so that the pause between chunks is the one asked for and
 * the joins do not click. Samples are mono floats in -1..1.
 */
object VieNeuAudio {
    /** An envelope (mean |x| over 10 ms windows) below this is silence. */
    private const val EDGE_THRESHOLD_DB = -45.0
    private const val EDGE_KEEP_SECONDS = 0.04
    private const val EDGE_FADE_SECONDS = 0.015

    /** Samples of silence at the start and at the end of [wav]. All silent gives (size, 0). */
    fun edgeSilence(wav: FloatArray, sampleRate: Int): Pair<Int, Int> {
        val window = max(1, sampleRate / 100)
        val windows = wav.size / window
        if (windows == 0) return wav.size to 0
        val threshold = 10.0.pow(EDGE_THRESHOLD_DB / 20)
        var first = -1
        var last = -1
        for (w in 0 until windows) {
            var sum = 0.0
            for (i in w * window until (w + 1) * window) sum += abs(wav[i])
            if (sum / window > threshold) {
                if (first < 0) first = w
                last = w
            }
        }
        if (first < 0) return wav.size to 0
        return first * window to wav.size - (last + 1) * window
    }

    /** [wav] with the model's own leading and trailing silence cut to 40 ms, and a 15 ms cosine fade at both ends. */
    fun trimAndFade(wav: FloatArray, sampleRate: Int): FloatArray {
        if (wav.isEmpty()) return wav
        val (lead, tail) = edgeSilence(wav, sampleRate)
        val keep = (EDGE_KEEP_SECONDS * sampleRate).toInt()
        val from = max(0, lead - keep)
        val to = wav.size - max(0, tail - keep)
        val out = wav.copyOfRange(from, max(from, to))
        val fade = min((EDGE_FADE_SECONDS * sampleRate).toInt(), out.size / 2)
        if (fade > 1) {
            for (i in 0 until fade) {
                val gain = (0.5 - 0.5 * cos(PI * i / (fade - 1))).toFloat()
                out[i] *= gain
                out[out.size - 1 - i] *= gain
            }
        }
        return out
    }

    /**
     * Samples of silence to put between [previous] and [next] so that the pause heard, counting the silence already at their
     * edges, is [pauseSeconds]. Zero when their edges already give that much.
     */
    fun pauseSamples(previous: FloatArray, next: FloatArray, sampleRate: Int, pauseSeconds: Float): Int {
        val (previousLead, previousTail) = edgeSilence(previous, sampleRate)
        val tail = if (previousLead == previous.size) previous.size else previousTail
        val (lead, _) = edgeSilence(next, sampleRate)
        return max(0, (pauseSeconds * sampleRate).toInt() - tail - lead)
    }
}
