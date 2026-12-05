package com.inkspire.ebookreader.tts.vieneu

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads paragraphs aloud with VieNeu-TTS: one thread generates chunks ahead while another plays them through an
 * [AudioTrack], so that, generation being faster than speech, playback never waits after the first chunk.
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
        class Audio(val paragraph: Int, val chunk: VieNeuChunk, val samples: FloatArray) : Item
        class ParagraphEnd(val paragraph: Int) : Item
        data object End : Item
    }

    /** One run of [speak]: its two threads, and the paragraph its playback waits to be told to continue with. */
    private inner class Session(val paragraphs: List<String>, val first: Int, val fromOffset: Int) {
        val cancelled = AtomicBoolean(false)
        val queue = LinkedBlockingQueue<Item>(QUEUE_AHEAD)
        val continueWith = LinkedBlockingQueue<Int>()

        @Volatile
        var awaiting: Int = -1
    }

    val voices: List<VieNeuVoice> by lazy { VieNeuVoice.presets(context.assets) }

    @Volatile
    var voice: VieNeuVoice? = null

    /** Speaking rate: 1 is the voice's own, 2 twice as fast. */
    @Volatile
    var speed: Float = 1f

    private val lock = Any()
    private var session: Session? = null
    private var synthesizer: VieNeuSynthesizer? = null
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

    /** Stops speaking and frees the model, some 300 MB. The next [speak] loads it again. */
    fun release() {
        synchronized(lock) {
            stopLocked()
            track?.release()
            track = null
        }
        synchronized(this) {
            synthesizer?.close()
            synthesizer = null
            g2p?.close()
            g2p = null
            chunker = null
        }
    }

    private fun generate(session: Session) {
        try {
            synchronized(this) {
                val directory = VieNeuModel.directory(context)
                val g2p = g2p ?: SeaG2p(java.io.File(directory, VieNeuModel.DICTIONARY)).also { g2p = it }
                val chunker = chunker ?: VieNeuChunker({ g2p.normalize(it) }, { SeaG2p.puncNorm(it) }).also { chunker = it }
                val synthesizer = synthesizer
                    ?: VieNeuSynthesizer(directory, VieNeuVoice.nullVoice(context.assets)).also { synthesizer = it }
                val voice = voice ?: voices.first()
                val speed = speed
                for (p in session.first until session.paragraphs.size) {
                    val from = if (p == session.first) session.fromOffset else 0
                    for (chunk in chunker.chunk(session.paragraphs[p], from)) {
                        if (session.cancelled.get()) return
                        val key = "${System.identityHashCode(session.paragraphs)}|$p|${chunk.start}|${voice.name}|$speed"
                        val samples = synchronized(recent) { recent[key] }
                            ?: synthesizer.synthesize(g2p.phonemize(chunk.text), voice, speed) { session.cancelled.get() }
                        if (session.cancelled.get()) return
                        synchronized(recent) { recent[key] = samples }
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
        var previous: Item.Audio? = null
        try {
            while (!session.cancelled.get()) {
                val item = session.queue.poll(POLL_MS, TimeUnit.MILLISECONDS) ?: continue
                when (item) {
                    is Item.Audio -> {
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) track.play()
                        previous?.let {
                            val pad = VieNeuAudio.pauseSamples(
                                it.samples, item.samples, VieNeuSynthesizer.SAMPLE_RATE, it.chunk.pauseSeconds
                            )
                            if (!write(session, track, FloatArray(pad))) return
                        }
                        if (session.cancelled.get()) return
                        listener.onChunkStart(item.paragraph, item.chunk.start, item.chunk.end)
                        if (!write(session, track, item.samples)) return
                        previous = item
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
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setSampleRate(VieNeuSynthesizer.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val minBuffer = AudioTrack.getMinBufferSize(
            VieNeuSynthesizer.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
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
    }

    private companion object {
        const val TAG = "VieNeuSpeaker"

        /** Chunks generated ahead of the one playing. Each is a few hundred KB. */
        const val QUEUE_AHEAD = 2
        const val RECENT_CHUNKS = 4
        const val POLL_MS = 100L

        /** 100 ms of audio. */
        const val SLICE = VieNeuSynthesizer.SAMPLE_RATE / 10
    }
}
