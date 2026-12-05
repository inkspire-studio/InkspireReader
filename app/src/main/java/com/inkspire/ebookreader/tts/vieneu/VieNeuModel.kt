package com.inkspire.ebookreader.tts.vieneu

import android.content.Context
import java.io.File

/**
 * The files VieNeu-TTS v3 Nano needs on the device, which are too large for the APK and are downloaded on first use.
 * Each is pinned to an exact revision and checked against its SHA-256 after download, because the voices shipped in
 * `assets/vieneu` and the phonemes from [SeaG2p] only match these versions.
 */
object VieNeuModel {
    /** One downloadable file: its name on the device, where it comes from, and what it must hash to. */
    data class ModelFile(val name: String, val url: String, val sha256: String, val bytes: Long)

    private const val NANO = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/58743fbdfbc6675cfdbe7b6f6d75489660cb16d9"
    private const val SEA_G2P = "https://github.com/pnnbao97/sea-g2p/releases/download/v0.11.0"

    const val TEXT_ENCODER = "text_encoder.onnx"
    const val DURATION_PREDICTOR = "duration_predictor.onnx"
    const val VECTOR_ESTIMATOR = "vector_estimator.onnx"
    const val CODEC_DECODER = "codec_decoder.onnx"
    const val CONFIG = "config.json"
    const val DICTIONARY = "sea_g2p.bin"

    val files = listOf(
        ModelFile(CONFIG, "$NANO/$CONFIG", "3762f1716fd8d7a1451ddf2e051c03b0a341e8adda4f1dbd0db0ae9777514e56", 2_927),
        ModelFile(
            DURATION_PREDICTOR, "$NANO/$DURATION_PREDICTOR",
            "20fd7fa60006d0a48ee82e0451b3f920d2052588c083c756cce669f3947c0a68", 727_809
        ),
        ModelFile(
            TEXT_ENCODER, "$NANO/$TEXT_ENCODER",
            "204f02cccae1f16ccb2d3840f05721a37fe250b82cbd456337a0ccb49615e4bf", 26_519_943
        ),
        ModelFile(
            DICTIONARY, "$SEA_G2P/$DICTIONARY",
            "4346e690d0711ebc5231e7a42c5c88aaf6e40377e894b4617c018fd81c6f4096", 62_829_820
        ),
        ModelFile(
            CODEC_DECODER, "$NANO/$CODEC_DECODER",
            "b0ab15e7828a39d53679e25b1ba4ba415a61311307202a6323130b9e1cc3029d", 99_319_941
        ),
        ModelFile(
            VECTOR_ESTIMATOR, "$NANO/$VECTOR_ESTIMATOR",
            "c6c1d4398ca35d3ad1bd3f0459413d1b975d09e7f2f3a2b4493a7b92bbf6ce93", 155_132_418
        ),
    )

    /** Bytes to download in all. */
    val totalBytes: Long = files.sumOf { it.bytes }

    /** Where the files live: app storage, so they go when the app is uninstalled. */
    fun directory(context: Context): File = File(context.filesDir, "vieneu")

    /**
     * Whether every file is in place. A file is moved there only after its hash checks out, so its size is enough here.
     */
    fun isInstalled(context: Context): Boolean {
        val dir = directory(context)
        return files.all { File(dir, it.name).length() == it.bytes }
    }

    /** Whether this device can run VieNeu at all: the phoneme library is built for arm64 only. */
    val isSupported: Boolean get() = SeaG2p.isSupported
}
