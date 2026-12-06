package com.inkspire.ebookreader.tts.vieneu.turbo

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turbo's output heads as ONNX Runtime sessions, built on the phone from the downloaded embeddings, to which they are tied:
 * a head's logits are its embedding table times the hidden state. ONNX Runtime does these products far faster than Kotlin,
 * and one small graph per head is needed because it runs a whole graph even when asked for one output.
 *
 * The 16 codebook heads use int8 weights, a quarter of the memory to read on every call: their top code matches float's
 * 96 to 100 % of the time and float's is always among their top five, while sampling draws from the top 25 anyway. The text
 * head, whose top token decides when speech ends, stays float.
 *
 * @param audio the codebook embeddings, codebooks x vocabulary x hidden.
 * @param text the text embeddings, vocabulary x hidden.
 */
internal class TurboHeads(
    private val env: OrtEnvironment, audio: FloatBuffer, codebooks: Int, vocabulary: Int, text: FloatBuffer, textVocabulary: Int,
    private val hidden: Int, options: OrtSession.SessionOptions,
) : Closeable {
    private val audioHeads = List(codebooks) { ch ->
        env.createSession(int8Head(audio, ch * vocabulary * hidden, vocabulary), options)
    }
    private val textHead = env.createSession(floatHead(text, textVocabulary), options)

    /** Logits of codebook [ch] for [h]. */
    fun audio(ch: Int, h: FloatArray): FloatArray = run(audioHeads[ch], h)

    /** Logits of the text head for [h]. */
    fun text(h: FloatArray): FloatArray = run(textHead, h)

    private fun run(session: OrtSession, h: FloatArray): FloatArray {
        val input = OnnxTensor.createTensor(env, FloatBuffer.wrap(h), longArrayOf(1, hidden.toLong()))
        try {
            return session.run(mapOf("h" to input)).use { r ->
                (r[0] as OnnxTensor).floatBuffer.let { b -> FloatArray(b.remaining()).also { b.get(it) } }
            }
        } finally {
            input.close()
        }
    }

    /**
     * The graph ONNX Runtime's dynamic quantization makes of a MatMul: the input quantized per call, the weight per output
     * column, symmetric, with scale max|w| / 127.
     */
    private fun int8Head(table: FloatBuffer, offset: Int, rows: Int): ByteArray {
        val scales = FloatArray(rows)
        // Stored hidden x rows, so that logits = h · w.
        val weights = ByteArray(hidden * rows)
        val row = FloatArray(hidden)
        val reader = table.duplicate()
        for (r in 0 until rows) {
            reader.position(offset + r * hidden)
            reader.get(row)
            var max = 0f
            for (v in row) max = maxOf(max, abs(v))
            val scale = if (max == 0f) 1f else max / 127f
            scales[r] = scale
            for (k in 0 until hidden) weights[k * rows + r] = (row[k] / scale).roundToInt().coerceIn(-127, 127).toByte()
        }
        val shape = longArrayOf(rows.toLong())
        return OnnxProto.model(
            nodes = listOf(
                OnnxProto.Node("DynamicQuantizeLinear", listOf("h"), listOf("hq", "hs", "hz")),
                OnnxProto.Node("Mul", listOf("hs", "ws"), listOf("s")),
                OnnxProto.Node("MatMulInteger", listOf("hq", "wq", "hz", "wz"), listOf("acc")),
                OnnxProto.Node("Cast", listOf("acc"), listOf("accf"), mapOf("to" to OnnxProto.FLOAT.toLong())),
                OnnxProto.Node("Mul", listOf("accf", "s"), listOf("logits")),
            ),
            initializers = listOf(
                OnnxProto.Initializer("wq", OnnxProto.INT8, longArrayOf(hidden.toLong(), rows.toLong()), weights),
                OnnxProto.Initializer("ws", OnnxProto.FLOAT, shape, floatBytes(scales)),
                OnnxProto.Initializer("wz", OnnxProto.INT8, shape, ByteArray(rows)),
            ),
            inputs = listOf(OnnxProto.Value("h", OnnxProto.FLOAT, longArrayOf(1, hidden.toLong()))),
            outputs = listOf(OnnxProto.Value("logits", OnnxProto.FLOAT, longArrayOf(1, rows.toLong()))),
        )
    }

    private fun floatHead(table: FloatBuffer, rows: Int): ByteArray {
        val weights = FloatArray(hidden * rows)
        val row = FloatArray(hidden)
        val reader = table.duplicate()
        for (r in 0 until rows) {
            reader.position(r * hidden)
            reader.get(row)
            for (k in 0 until hidden) weights[k * rows + r] = row[k]
        }
        return OnnxProto.model(
            nodes = listOf(OnnxProto.Node("MatMul", listOf("h", "w"), listOf("logits"))),
            initializers = listOf(OnnxProto.Initializer("w", OnnxProto.FLOAT, longArrayOf(hidden.toLong(), rows.toLong()), floatBytes(weights))),
            inputs = listOf(OnnxProto.Value("h", OnnxProto.FLOAT, longArrayOf(1, hidden.toLong()))),
            outputs = listOf(OnnxProto.Value("logits", OnnxProto.FLOAT, longArrayOf(1, rows.toLong()))),
        )
    }

    private fun floatBytes(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(values)
        return buffer.array()
    }

    override fun close() {
        (audioHeads + textHead).forEach { it.close() }
    }
}
