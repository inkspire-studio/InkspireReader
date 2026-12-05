package com.inkspire.ebookreader.domain.model

import androidx.compose.runtime.Immutable
import java.util.Locale

@Immutable
data class TTSPreferences (
    val speed: Float = 1f,
    val pitch: Float = 1f,
    val locale: String = Locale.getDefault().stripExtensions().toLanguageTag(),
    val voice: String = "",
    /** Package name of the chosen speech engine; empty means the engine the system is set to. */
    val engine: String = "",
)