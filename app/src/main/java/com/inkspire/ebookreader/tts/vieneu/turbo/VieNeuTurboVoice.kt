package com.inkspire.ebookreader.tts.vieneu.turbo

import android.content.res.AssetManager
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A VieNeu-TTS v3 Turbo speaker: the 192-float x-vector of who speaks, and a few seconds of their speech as codec frames,
 * which the model continues in the same voice. The presets are exported to `assets/vieneu` by
 * `tools/vieneu/export_turbo_voices.py`.
 *
 * @property description the model author's description, in Vietnamese, such as "Nữ · Bắc · Phong cách đọc truyện".
 * @property codes reference frames, each [VieNeuTurboSynthesizer.CODEBOOKS] codes of the MOSS codec at 12.5 frames per second.
 */
class VieNeuTurboVoice(
    val name: String, val description: String, val speaker: FloatArray, val codes: Array<IntArray>,
) {
    companion object {
        private const val SPEAKER_SIZE = 192

        /** The preset voices, the model's default first. */
        fun presets(assets: AssetManager): List<VieNeuTurboVoice> {
            val index = JSONObject(assets.open("vieneu/turbo_voices.json").bufferedReader().use { it.readText() })
                .getJSONArray("voices")
            val data = ByteBuffer.wrap(assets.open("vieneu/turbo_voices.bin").use { it.readBytes() }).order(ByteOrder.LITTLE_ENDIAN)
            return List(index.length()) { i ->
                val entry = index.getJSONObject(i)
                val speaker = FloatArray(SPEAKER_SIZE) { data.getFloat() }
                val codes = Array(entry.getInt("frames")) {
                    IntArray(VieNeuTurboSynthesizer.CODEBOOKS) { data.getShort().toInt() }
                }
                VieNeuTurboVoice(entry.getString("name"), entry.optString("description"), speaker, codes)
            }
        }
    }
}
