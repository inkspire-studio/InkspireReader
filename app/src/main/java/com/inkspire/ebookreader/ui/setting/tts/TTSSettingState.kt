package com.inkspire.ebookreader.ui.setting.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import com.inkspire.ebookreader.tts.vieneu.turbo.VieNeuTurboVoice
import androidx.compose.runtime.Immutable
import com.inkspire.ebookreader.ui.setting.tts.common.TTSSettingScreenType
import java.util.Locale

@Immutable
data class TTSSettingState(
    val languages: List<Locale> = emptyList(),
    val voices: List<Voice> = emptyList(),
    val engines: List<TextToSpeech.EngineInfo> = emptyList(),
    /** Package name of the engine the system is set to, which is in use while the user has not picked one. */
    val systemDefaultEngine: String = "",
    /** Whether VieNeu can run on this phone at all; when false it is not offered. */
    val vieNeuSupported: Boolean = false,
    /** Whether VieNeu's files are downloaded. */
    val vieNeuInstalled: Boolean = false,
    /** How much of VieNeu's download is done, 0 to 1, while it runs; null otherwise. */
    val vieNeuDownloadProgress: Float? = null,
    val vieNeuDownloadFailed: Boolean = false,
    /** What downloading VieNeu would fetch: less than all of it on a phone that kept the dictionary of an earlier model. */
    val vieNeuMissingBytes: Long = 0,
    val vieNeuVoices: List<VieNeuTurboVoice> = emptyList(),
    val selectedScreenType: TTSSettingScreenType = TTSSettingScreenType.NORMAL_SETTING
)
