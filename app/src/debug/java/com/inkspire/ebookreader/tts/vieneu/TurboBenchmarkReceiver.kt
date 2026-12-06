package com.inkspire.ebookreader.tts.vieneu

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboSynthesizer
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboVoice
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.concurrent.thread

/**
 * Debug-only benchmark of VieNeu v3 Turbo on the chunks of a test passage. Logs the time to load, the real-time factor per
 * chunk, and a replay of the timeline as a listener would hear it (the wait before the first sound and every stall), under
 * the tag `TurboBench`, and writes the reading to `bench_turbo.wav` in the app's external files folder. Each chunk is decoded
 * on a second thread while the next is generated, as the reader does. Start it with the app open:
 *
 * `adb shell am broadcast -n com.inkspire.ebookreader/com.inkspire.ebookreader.tts.vieneu.TurboBenchmarkReceiver
 *   --ei threads 2 --ei small 1 --ei codec 6`
 *
 * The model's files must be downloaded first, from the speech settings.
 */
class TurboBenchmarkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val threads = intent.getIntExtra("threads", 2)
        val small = intent.getIntExtra("small", 1)
        val codecThreads = intent.getIntExtra("codec", 6)
        val voiceName = intent.getStringExtra("voice")
        val app = context.applicationContext
        thread(name = "TurboBench") {
            try {
                val g2p = SeaG2p(VieNeuModel.dictionary(app))
                val chunker = VieNeuChunker({ g2p.normalize(it) }, { SeaG2p.puncNorm(it) })
                val chunks = PASSAGE.flatMap { chunker.chunk(it) }
                val phonemes = chunks.map { g2p.phonemize(it.text) }
                Log.i(TAG, "${chunks.size} chunks, ${Runtime.getRuntime().availableProcessors()} cores")
                turbo(app, chunks, phonemes, threads, small, codecThreads, voiceName)
                g2p.close()
                Log.i(TAG, "done")
            } catch (e: Throwable) {
                Log.e(TAG, "benchmark failed", e)
            }
        }
    }

    private fun turbo(
        context: Context, chunks: List<VieNeuChunk>, phonemes: List<String>, threads: Int, small: Int, codecThreads: Int,
        voiceName: String?,
    ) {
        var t0 = System.nanoTime()
        val synth = VieNeuTurboSynthesizer(VieNeuModel.directory(context), threads, small, codecThreads)
        val voices = VieNeuTurboVoice.presets(context.assets)
        val voice = voices.firstOrNull { it.name == voiceName } ?: voices.first()
        val anchor = synth.anchor(voice)
        Log.i(TAG, "turbo loaded in %.0f ms, threads $threads/$small/codec $codecThreads, voice ${voice.name}".format(ms(t0)))

        val codecThread = Executors.newSingleThreadExecutor()
        val start = System.nanoTime()
        val decoded = ArrayList<Future<Pair<FloatArray, Double>>>()
        for ((i, chunk) in chunks.withIndex()) {
            t0 = System.nanoTime()
            val frames = synth.generate(phonemes[i], voice, anchor)
            val took = ms(t0)
            val t = synth.timings
            val seconds = frames.size * 0.08
            Log.i(
                TAG, "turbo #$i ${chunk.text.length} chars, ${t.promptTokens} prompt, ${t.frames} frames: " +
                    "generated %.2f s audio in %.2f s, RTF %.2f | prefill %.0f backbone %.0f acoustic %.0f heads %.0f sampling %.0f ms"
                        .format(seconds, took / 1000, took / 1000 / seconds, t.prefill, t.backbone, t.acoustic, t.heads, t.sampling)
            )
            decoded += codecThread.submit<Pair<FloatArray, Double>> {
                val c0 = System.nanoTime()
                val wav = synth.decode(frames)
                Log.i(TAG, "turbo #$i codec %.0f ms".format(ms(c0)))
                wav to ms(start) / 1000
            }
        }
        val results = decoded.map { it.get() }
        codecThread.shutdown()
        replay("turbo", chunks, results.map { it.first.size.toDouble() / VieNeuTurboSynthesizer.SAMPLE_RATE }, results.map { it.second })
        synth.close()
        writeTurbo(context, chunks, results.map { it.first })
    }

    private fun writeTurbo(context: Context, chunks: List<VieNeuChunk>, wavs: List<FloatArray>) {
        val out = mutableListOf<FloatArray>()
        for ((i, chunk) in chunks.withIndex()) {
            out += wavs[i]
            out += FloatArray((chunk.pauseSeconds * VieNeuTurboSynthesizer.SAMPLE_RATE).toInt())
        }
        writeWav(File(context.getExternalFilesDir(null), "bench_turbo.wav"), out, VieNeuTurboSynthesizer.SAMPLE_RATE)
    }

    /**
     * Logs what a listener would hear: playback starts when chunk 0 is ready, and chunk i plays after chunk i-1 and its pause,
     * or when it is ready, whichever is later. [ready] is when each chunk was ready, in seconds from the start.
     */
    private fun replay(engine: String, chunks: List<VieNeuChunk>, durations: List<Double>, ready: List<Double>) {
        var clock = ready[0]
        var stalls = 0.0
        var count = 0
        for (i in chunks.indices) {
            if (ready[i] > clock) {
                stalls += ready[i] - clock
                count++
                clock = ready[i]
            }
            clock += durations[i] + chunks[i].pauseSeconds
        }
        val audio = durations.sum()
        Log.i(
            TAG, "$engine total: %.1f s audio, all ready at %.1f s, effective RTF %.2f | first sound after %.1f s, %d stalls, %.1f s of stalling"
                .format(audio, ready.last(), ready.last() / audio, ready[0], count, stalls)
        )
    }

    /** Mono 16-bit PCM WAV of [parts] played one after another. */
    private fun writeWav(file: File, parts: List<FloatArray>, sampleRate: Int) {
        val samples = parts.sumOf { it.size }
        DataOutputStream(FileOutputStream(file).buffered()).use { o ->
            fun le32(v: Int) = o.writeInt(Integer.reverseBytes(v))
            fun le16(v: Int) = o.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
            o.writeBytes("RIFF"); le32(36 + samples * 2); o.writeBytes("WAVEfmt ")
            le32(16); le16(1); le16(1); le32(sampleRate); le32(sampleRate * 2); le16(2); le16(16)
            o.writeBytes("data"); le32(samples * 2)
            for (part in parts) for (s in part) le16((s.coerceIn(-1f, 1f) * 32767).toInt())
        }
        Log.i(TAG, "wrote ${file.path}")
    }

    private fun ms(since: Long) = (System.nanoTime() - since) / 1e6

    private companion object {
        const val TAG = "TurboBench"

        /** An ordinary passage of narration and dialogue, written for this benchmark. */
        val PASSAGE = listOf(
            "Chiều hôm ấy, trời đổ mưa từ lúc bốn giờ. Lan ngồi bên cửa sổ, tay cầm cuốn sách đã đọc dở từ tuần trước, " +
                "nhưng mắt cô cứ nhìn ra con đường loang loáng nước ngoài kia.",
            "\"Con có định ăn cơm không?\" mẹ cô hỏi vọng từ dưới bếp. Lan đáp rằng cô sẽ xuống ngay, rồi lại ngồi yên thêm " +
                "mười lăm phút nữa.",
            "Năm 2019, khi gia đình chuyển về Hà Nội, cô mới mười hai tuổi. Mọi thứ khi ấy đều lạ lẫm: tiếng xe máy, " +
                "mùi phở buổi sáng, và cả những người hàng xóm nói giọng khác hẳn quê cô.",
            "Bây giờ thì khác rồi. Cô đã quen với thành phố này, quen đến mức đôi khi quên mất mình từng là người nơi khác.",
        )
    }
}
