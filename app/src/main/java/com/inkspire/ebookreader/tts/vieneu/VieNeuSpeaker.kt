package com.inkspire.ebookreader.tts.vieneu

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.util.Log
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboSynthesizer
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboVoice
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads paragraphs aloud with VieNeu-TTS v3 Turbo: one thread generates each chunk's codec frames, a second decodes them
 * into samples while the first goes on with the next chunk, and a third plays them through an [AudioTrack]. Only with
 * the two overlapping does the model keep up with speech on a weak phone, and only just, so playback starts once
 * [START_BUFFER_SECONDS] of audio is ready: otherwise a short first chunk followed by a long one stalls.
 *
 * Generation runs on past the paragraph being read into the next ones, but playback stops at each paragraph's end, reports
 * it through [Listener.onParagraphDone] and waits for [speak] to be called for the next paragraph: the reader decides what
 * comes next, and its highlight must not run ahead of the paragraph it shows. When it does ask for the next paragraph, the
 * audio is usually ready and plays without a gap.
 *
 * Highlighting is by chunk, one or more sentences, because the model does not report where each word falls.
 */
class VieNeuSpeaker(private val context: Context, private val listener: Listener) {
    /** What playback reports, on the playback thread. */
    interface Listener {
        /** The chunk between [start] and [end] of paragraph [paragraph] has started playing. */
        fun onChunkStart(paragraph: Int, start: Int, end: Int)

        /** Paragraph [paragraph] has been played to its end. */
        fun onParagraphDone(paragraph: Int)

        /** Speaking stopped on [error]. */
        fun onError(error: Throwable)
    }

    private sealed interface Item {
        class Audio(val paragraph: Int, val chunk: VieNeuChunk, val samples: Future<FloatArray>) : Item
        class ParagraphEnd(val paragraph: Int) : Item
        data object End : Item
    }

    /** One run of [speak]: its two threads, and the paragraph its playback waits to be told to continue with. */
    private inner class Session(val paragraphs: List<String>, val first: Int, val fromOffset: Int) {
        val cancelled = AtomicBoolean(false)
        val queue = LinkedBlockingQueue<Item>(QUEUE_AHEAD)
        val continueWith = LinkedBlockingQueue<Int>()

        /** Seconds of audio finished so far, which playback waits on before it starts. */
        @Volatile
        var readySeconds = 0f
            private set

        @Synchronized
        fun addReady(seconds: Float) {
            readySeconds += seconds
        }

        @Volatile
        var generated = false

        @Volatile
        var awaiting: Int = -1
    }

    val voices: List<VieNeuTurboVoice> by lazy { VieNeuTurboVoice.presets(context.assets) }

    @Volatile
    var voice: VieNeuTurboVoice? = null

    /**
     * Speaking rate: 1 is the voice's own, 2 twice as fast. The model has no speed of its own, so playback is stretched,
     * which keeps the pitch.
     */
    @Volatile
    var speed: Float = 1f
        set(value) {
            field = value
            synchronized(lock) { track?.let { applyPlaybackSpeed(it) } }
        }

    private val lock = Any()
    private var session: Session? = null
    private var synthesizer: VieNeuTurboSynthesizer? = null
    /** Each voice's [VieNeuTurboSynthesizer.anchor], by name, computed once per loaded model. */
    private val anchors = HashMap<String, FloatArray>()
    private var decoder: ExecutorService? = null
    private var g2p: SeaG2p? = null
    private var chunker: VieNeuChunker? = null
    private var track: AudioTrack? = null

    /** The audio of the last chunks generated, so that resuming after a pause does not generate them again. */
    private val recent = object : LinkedHashMap<String, FloatArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FloatArray>?) = size > RECENT_CHUNKS
    }

    /**
     * Speaks [paragraphs] from paragraph [paragraph], starting at char [fromOffset] of it, and goes on paragraph by paragraph
     * as long as each is asked for in turn. Asking for the paragraph that playback is waiting at continues the same run.
     */
    fun speak(paragraphs: List<String>, paragraph: Int, fromOffset: Int = 0) {
        synchronized(lock) {
            val current = session
            if (current != null && !current.cancelled.get() && current.paragraphs === paragraphs && fromOffset == 0 &&
                current.awaiting == paragraph
            ) {
                current.awaiting = -1
                current.continueWith.put(paragraph)
                return
            }
            stopLocked()
            val next = Session(paragraphs, paragraph, fromOffset)
            session = next
            Thread({ generate(next) }, "VieNeu-generate").start()
            Thread({ play(next) }, "VieNeu-play").start()
        }
    }

    /** Stops speaking at once. */
    fun stop() = synchronized(lock) { stopLocked() }

    private fun stopLocked() {
        val current = session ?: return
        current.cancelled.set(true)
        current.queue.clear()
        current.continueWith.put(-1)
        track?.let {
            it.pause()
            it.flush()
        }
        session = null
    }

    /** Stops speaking and frees the model, some 300 to 400 MB. The next [speak] loads it again. */
    fun release() {
        synchronized(lock) {
            stopLocked()
            track?.release()
            track = null
        }
        synchronized(this) {
            decoder?.shutdownNow()
            decoder = null
            synthesizer?.close()
            synthesizer = null
            anchors.clear()
            g2p?.close()
            g2p = null
            chunker = null
        }
    }

    private fun generate(session: Session) {
        try {
            generateLocked(session)
        } finally {
            session.generated = true
        }
    }

    private fun generateLocked(session: Session) {
        try {
            synchronized(this) {
                val g2p = g2p ?: SeaG2p(VieNeuModel.dictionary(context)).also { g2p = it }
                val chunker = chunker ?: VieNeuChunker({ g2p.normalize(it) }, { SeaG2p.puncNorm(it) }).also { chunker = it }
                val synthesizer = synthesizer ?: VieNeuTurboSynthesizer(VieNeuModel.directory(context)).also { synthesizer = it }
                val decoder = decoder ?: Executors.newSingleThreadExecutor { Thread(it, "VieNeu-decode") }.also { decoder = it }
                val voice = voice ?: voices.first()
                val anchor = anchors.getOrPut(voice.name) { synthesizer.anchor(voice) }
                for (p in session.first until session.paragraphs.size) {
                    val from = if (p == session.first) session.fromOffset else 0
                    for (chunk in chunker.chunk(session.paragraphs[p], from)) {
                        if (session.cancelled.get()) return
                        val key = "${System.identityHashCode(session.paragraphs)}|$p|${chunk.start}|${voice.name}"
                        val cached = synchronized(recent) { recent[key] }
                        val samples: Future<FloatArray> = if (cached != null) {
                            session.addReady(cached.size.toFloat() / SAMPLE_RATE)
                            CompletableFuture.completedFuture(cached)
                        } else {
                            val frames = synthesizer.generate(g2p.phonemize(chunk.text), voice, anchor) { session.cancelled.get() }
                            if (session.cancelled.get()) return
                            decoder.submit<FloatArray> {
                                val out = synthesizer.decode(frames)
                                if (out.isNotEmpty()) synchronized(recent) { recent[key] = out }
                                session.addReady(out.size.toFloat() / SAMPLE_RATE)
                                out
                            }
                        }
                        if (!offer(session, Item.Audio(p, chunk, samples))) return
                    }
                    if (!offer(session, Item.ParagraphEnd(p))) return
                }
                offer(session, Item.End)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "generation failed", e)
            if (!session.cancelled.get()) {
                session.cancelled.set(true)
                listener.onError(e)
            }
        }
    }

    /** Waits for room in the queue. False when the session was cancelled meanwhile. */
    private fun offer(session: Session, item: Item): Boolean {
        while (!session.cancelled.get()) {
            if (session.queue.offer(item, POLL_MS, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    private fun play(session: Session) {
        val track = synchronized(lock) { track ?: createTrack().also { track = it } }
        var previous: FloatArray? = null
        var previousPause = 0f
        var started = false
        try {
            while (!session.cancelled.get()) {
                val item = session.queue.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                when (item) {
                    is Item.Audio -> {
                        if (!started) {
                            awaitStartBuffer(session)
                            started = true
                        }
                        val samples = await(session, item.samples) ?: return
                        if (samples.isEmpty()) continue
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                        previous?.let {
                            val pad = VieNeuAudio.pauseSamples(it, samples, SAMPLE_RATE, previousPause)
                            if (!write(session, track, FloatArray(pad))) return
                        }
                        if (session.cancelled.get()) return
                        listener.onChunkStart(item.paragraph, item.chunk.start, item.chunk.end)
                        if (!write(session, track, samples)) return
                        previous = samples
                        previousPause = item.chunk.pauseSeconds
                    }

                    is Item.ParagraphEnd -> {
                        session.awaiting = item.paragraph + 1
                        listener.onParagraphDone(item.paragraph)
                        val next = session.continueWith.take()
                        if (next < 0 || session.cancelled.get()) return
                    }

                    Item.End -> return
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Waits until [START_BUFFER_SECONDS] of audio are ready, generation has ended, or the queue is full, so that generation
     * cannot be waiting on playback while playback waits on it.
     */
    private fun awaitStartBuffer(session: Session) {
        while (!session.cancelled.get() && session.readySeconds < START_BUFFER_SECONDS && !session.generated &&
            session.queue.remainingCapacity() > 0
        ) {
            Thread.sleep(BUFFER_POLL_MS)
        }
    }

    /** The finished samples of [future]; null when the session was cancelled meanwhile or finishing them failed. */
    private fun await(session: Session, future: Future<FloatArray>): FloatArray? {
        while (!session.cancelled.get()) {
            try {
                return future.get(POLL_MS, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
            } catch (e: ExecutionException) {
                Log.e(TAG, "decoding failed", e)
                if (!session.cancelled.getAndSet(true)) listener.onError(e.cause ?: e)
                return null
            }
        }
        return null
    }

    /** Writes [samples] in slices of [SLICE] so that a stop is heard within one slice. False when cancelled. */
    private fun write(session: Session, track: AudioTrack, samples: FloatArray): Boolean {
        var offset = 0
        while (offset < samples.size) {
            if (session.cancelled.get()) return false
            val count = minOf(SLICE, samples.size - offset)
            val written = track.write(samples, offset, count, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) return !session.cancelled.get()
            offset += written
        }
        return true
    }

    private fun createTrack(): AudioTrack {
        val sampleRate = SAMPLE_RATE
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(format)
            .setBufferSizeInBytes(minBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { applyPlaybackSpeed(it) }
    }

    /** Stretches [track] to [speed]. */
    private fun applyPlaybackSpeed(track: AudioTrack) {
        val speed = speed
        runCatching { track.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f) }
            .onFailure { Log.w(TAG, "cannot play at speed $speed", it) }
    }

    private companion object {
        const val TAG = "VieNeuSpeaker"
        const val SAMPLE_RATE = VieNeuTurboSynthesizer.SAMPLE_RATE
        const val START_BUFFER_SECONDS = 4f

        /** Chunks generated ahead of the one playing. Each is a few hundred KB, up to about 1 MB. */
        const val QUEUE_AHEAD = 3
        const val RECENT_CHUNKS = 4
        const val POLL_MS = 100L
        const val BUFFER_POLL_MS = 50L

        /** Samples per write: 50 ms. */
        const val SLICE = 2_400
    }
}
