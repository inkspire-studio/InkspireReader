package com.inkspire.ebookreader.tts.vieneu

import android.content.Context
import java.io.File

/**
 * VieNeu-TTS v3 Turbo, its int8 export, and the files it needs on the device, which are too large for the APK and are
 * downloaded on first use. Each file is pinned to an exact revision and checked against its SHA-256 after download, because
 * the voices shipped in `assets/vieneu` and the phonemes from [SeaG2p] only match these versions. The MOSS codec comes from
 * the codec's own repository.
 */
object VieNeuModel {
    /** The value stored as the speech engine preference when VieNeu is chosen. */


    /** One downloadable file: its name on the device, where it comes from, and what it must hash to. */
    data class ModelFile(val name: String, val url: String, val sha256: String, val bytes: Long)

    val files = listOf(
        ModelFile("config.json", "$TURBO_REPO/config.json", "a9f8d9c4b4736448ab355d1a98cfe48f5e39aecf2916c37b0806c228612e9a2d", 2_152),
        ModelFile(
            "tokenizer.json", "$TURBO_REPO/tokenizer.json",
            "6cc6bcbe380b8c37bd9f2514e37c5dfa3e00e122c6e3125dae5c4afe48e39158", 22_320
        ),
        ModelFile(
            "vieneu_prefill.onnx", "$TURBO_REPO/vieneu_prefill.onnx",
            "c6a80dabf67c820de798f8deb7d4e0f37d81b5d76e33fbe20ab5a67f2d371f4e", 1_090_823
        ),
        ModelFile(
            "vieneu_decode_step.onnx", "$TURBO_REPO/vieneu_decode_step.onnx",
            "2c5b30bd8ccb751c58d651f44c074df10c4113efd08719adaa8e3dec6a6ce2ca", 1_062_040
        ),
        ModelFile(
            "vieneu_acoustic_cached.onnx", "$TURBO_REPO/vieneu_acoustic_cached.onnx",
            "f631e3387c788c3d8b9a5ac5df94952af5bc4c4d1049ff8a751e76a246fff2d4", 7_207_223
        ),
        ModelFile(
            "moss_audio_tokenizer_decode_full.onnx", "$CODEC_REPO/moss_audio_tokenizer_decode_full.onnx",
            "0fbbafe3fd4afa2a019af5c5ced204af6e2d1db044fa40f021525d2aee95b4ac", 681_902
        ),
        ModelFile(
            "moss_audio_tokenizer_decode_shared.data", "$CODEC_REPO/moss_audio_tokenizer_decode_shared.data",
            "e69d52e0f4e84ca27850557ee54face46632d3a5a16c89bd246c7c408466dcad", 44_198_912
        ),
        ModelFile(
            "vieneu_v3_heads.npz", "$TURBO_REPO/vieneu_v3_heads.npz",
            "fb22484baa424bbb775133a6e5f0d00d6299b2b256fbe3312a864b85b9aed01e", 52_219_622
        ),
        ModelFile(
            "sea_g2p.bin", "https://github.com/pnnbao97/sea-g2p/releases/download/v0.11.0/sea_g2p.bin",
            "4346e690d0711ebc5231e7a42c5c88aaf6e40377e894b4617c018fd81c6f4096", 62_829_820
        ),
        ModelFile(
            "vieneu_backbone_shared.data", "$TURBO_REPO/vieneu_backbone_shared.data",
            "bb683925f7c8d826fadca4f8a0252ae4d5fc5b7837c14f6857e18f4c6666588d", 103_891_968
        ),
    )

    /** Bytes to download in all, counting files that may already be on the phone. */
    val totalBytes: Long get() = files.sumOf { it.bytes }

    /** Whether this device can run VieNeu at all: the phoneme library is built for arm64 only. */
    val isSupported: Boolean get() = SeaG2p.isSupported

    /** Where the files live: app storage, so they go when the app is uninstalled. */
    fun directory(context: Context): File = File(context.filesDir, "vieneu")

    /** Where [file] goes on the device. */
    fun fileOf(context: Context, file: ModelFile): File = File(directory(context), file.name)

    /** The phoneme dictionary. */
    fun dictionary(context: Context): File = File(directory(context), "sea_g2p.bin")

    /**
     * Whether every file is in place. A file is moved there only after its hash checks out, so its size is enough here.
     */
    fun isInstalled(context: Context): Boolean = files.all { fileOf(context, it).length() == it.bytes }

    /** Bytes still to download: the files not yet in place, such as all but the dictionary on a phone that already has it. */
    fun missingBytes(context: Context): Long = files.filter { fileOf(context, it).length() != it.bytes }.sumOf { it.bytes }

    /**
     * Deletes what VieNeu-TTS v3 Nano, the model the app used before, left in [directory]: some 280 MB nothing reads. Its
     * phoneme dictionary is the same file and stays; its `config.json` has the same name and is replaced on download.
     */
    fun removeObsolete(context: Context) {
        for (name in OBSOLETE_FILES) File(directory(context), name).delete()
    }

    private val OBSOLETE_FILES = listOf(
        "duration_predictor.onnx", "text_encoder.onnx", "codec_decoder.onnx", "vector_estimator.onnx",
    )
}

private const val TURBO_REPO =
    "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Turbo/resolve/b5daee790bf7f94da74232259b4d8388dd2b80a7/onnx_int8"
private const val CODEC_REPO =
    "https://huggingface.co/OpenMOSS-Team/MOSS-Audio-Tokenizer-Nano-ONNX/resolve/ceff0d0749bfb3fa2d61149794ec6feef0d1e1ae"
