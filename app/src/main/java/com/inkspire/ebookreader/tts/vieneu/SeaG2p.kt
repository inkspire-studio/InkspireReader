package com.inkspire.ebookreader.tts.vieneu

import java.io.Closeable
import java.io.File

/**
 * Vietnamese text normalization and phonemes, from sea-g2p (native, `native/sea-g2p-jni`), the front end VieNeu-TTS was
 * trained on: its phonemes are the model's input, so another phonemizer would mispronounce. Normalization rewrites numbers,
 * dates, units and abbreviations into words; English words inside Vietnamese text are read as English.
 *
 * Opening memory-maps [dictionary] (`sea_g2p.bin`, about 60 MB). One instance is not thread-safe: calls are serialized here.
 * The library exists only for arm64 phones, see [isSupported].
 */
class SeaG2p(dictionary: File) : Closeable {
    private var handle: Long = run {
        check(isSupported) { "sea-g2p is not built for this device" }
        nativeOpen(dictionary.path)
    }

    /** [text] with numbers, dates and abbreviations written out. [puncNorm] applies [puncNorm] to the result. */
    @Synchronized
    fun normalize(text: String, puncNorm: Boolean = false): String = nativeNormalize(checkOpen(), text, puncNorm)

    /** Normalizes [text], then turns it into the phoneme string the model reads. */
    @Synchronized
    fun phonemize(text: String, puncNorm: Boolean = true): String = nativePhonemize(checkOpen(), text, puncNorm)

    @Synchronized
    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private fun checkOpen(): Long = handle.also { check(it != 0L) { "sea-g2p is closed" } }

    companion object {
        /** Whether this device can load the library: it is built for arm64-v8a only. */
        val isSupported: Boolean by lazy {
            android.os.Build.SUPPORTED_ABIS.contains("arm64-v8a") && runCatching { System.loadLibrary("sea_g2p_jni") }.isSuccess
        }

        /**
         * The rule VieNeu applies to the end of each chunk: under five words it ends in exactly one "."; longer, "." is added
         * when it lacks a final `, . ! ?`. The model was trained on text ending this way.
         */
        fun puncNorm(text: String): String = nativePuncNorm(text)

        @JvmStatic private external fun nativeOpen(dictPath: String): Long
        @JvmStatic private external fun nativeClose(handle: Long)
        @JvmStatic private external fun nativeNormalize(handle: Long, text: String, puncNorm: Boolean): String
        @JvmStatic private external fun nativePhonemize(handle: Long, text: String, puncNorm: Boolean): String
        @JvmStatic private external fun nativePuncNorm(text: String): String
    }
}
