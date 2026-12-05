package com.inkspire.ebookreader.tts.vieneu

import android.content.res.AssetManager
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A VieNeu-TTS speaker: the 192-float x-vector of who speaks and the 50x256 style tokens of how. The presets come from the
 * model's own voice file, exported to `assets/vieneu` by `tools/vieneu/export_voices.py`.
 *
 * @property description the model author's description, in Vietnamese, such as "Nữ · Bắc · Phong cách đọc truyện".
 */
class VieNeuVoice(val name: String, val description: String, val speaker: FloatArray, val style: FloatArray) {
    companion object {
        const val SPEAKER_SIZE = 192
        const val STYLE_ROWS = 50
        const val STYLE_WIDTH = 256
        private const val FLOATS = SPEAKER_SIZE + STYLE_ROWS * STYLE_WIDTH

        /** The preset voices, the model's default first. */
        fun presets(assets: AssetManager): List<VieNeuVoice> {
            val index = JSONObject(assets.open("vieneu/voices.json").bufferedReader().use { it.readText() })
                .getJSONArray("voices")
            val floats = readFloats(assets, "vieneu/voices.bin")
            return List(index.length()) { i ->
                val entry = index.getJSONObject(i)
                voiceAt(floats, i * FLOATS, entry.getString("name"), entry.optString("description"))
            }
        }

        /** The null voice that classifier-free guidance compares against: not a speaker anyone hears. */
        fun nullVoice(assets: AssetManager): VieNeuVoice = voiceAt(readFloats(assets, "vieneu/null_voice.bin"), 0, "", "")

        private fun voiceAt(floats: FloatArray, offset: Int, name: String, description: String) = VieNeuVoice(
            name = name,
            description = description,
            speaker = floats.copyOfRange(offset, offset + SPEAKER_SIZE),
            style = floats.copyOfRange(offset + SPEAKER_SIZE, offset + FLOATS),
        )

        private fun readFloats(assets: AssetManager, path: String): FloatArray {
            val bytes = assets.open(path).use { it.readBytes() }
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(buffer.remaining()).also { buffer.get(it) }
        }
    }
}
