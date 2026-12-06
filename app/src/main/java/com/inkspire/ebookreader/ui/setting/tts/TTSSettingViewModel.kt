package com.inkspire.ebookreader.ui.setting.tts

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.inkspire.ebookreader.domain.usecase.TTSSettingDataStoreUseCase
import com.inkspire.ebookreader.tts.vieneu.VieNeuModel
import com.inkspire.ebookreader.ui.bookcontent.tts.TTSManager
import com.inkspire.ebookreader.worker.VieNeuDownloadWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class TTSSettingViewModel(
    private val application: Application,
    private val ttsManager: TTSManager,
    private val datastoreUseCase: TTSSettingDataStoreUseCase
) : ViewModel() {
    private val _state = MutableStateFlow(TTSSettingState())
    val state = _state.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        _state.value
    )

    init {
        viewModelScope.launch {
            ttsManager.isReady.filter { it }.collect {
                val (languages, voices) = ttsManager.getAvailableVoicesAndLanguages()
                _state.update {
                    it.copy(
                        languages = languages,
                        voices = voices,
                        engines = ttsManager.installedEngines(),
                        systemDefaultEngine = ttsManager.systemDefaultEngine()
                    )
                }
            }
        }

        if (VieNeuModel.isSupported) {
            _state.update {
                it.copy(
                    vieNeuSupported = true,
                    vieNeuInstalled = ttsManager.isVieNeuInstalled(),
                    vieNeuMissingBytes = VieNeuModel.missingBytes(application),
                    vieNeuVoices = ttsManager.vieNeuVoices()
                )
            }
            viewModelScope.launch {
                WorkManager.getInstance(application).getWorkInfosForUniqueWorkFlow(VieNeuDownloadWorker.WORK_NAME)
                    .collect { infos -> onDownloadUpdate(infos.lastOrNull()) }
            }
        }
    }

    private fun onDownloadUpdate(info: WorkInfo?) {
        val progress = when (info?.state) {
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> 0f
            WorkInfo.State.RUNNING -> {
                val total = info.progress.getLong(VieNeuDownloadWorker.KEY_TOTAL, 0L)
                if (total > 0) info.progress.getLong(VieNeuDownloadWorker.KEY_BYTES, 0L).toFloat() / total else 0f
            }
            else -> null
        }
        _state.update {
            it.copy(
                vieNeuDownloadProgress = progress,
                vieNeuDownloadFailed = info?.state == WorkInfo.State.FAILED,
                vieNeuInstalled = ttsManager.isVieNeuInstalled(),
                vieNeuMissingBytes = VieNeuModel.missingBytes(application)
            )
        }
    }

    fun onAction(action: TTSSettingAction) {
        viewModelScope.launch {
            when (action) {
                is TTSSettingAction.UpdateLanguage -> {
                    datastoreUseCase.setTTSLocale(action.language.toLanguageTag())
                    val selectedVoice = action.tts.voices?.find {
                        it.locale == action.language
                    } ?: action.tts.defaultVoice
                    datastoreUseCase.setTTSVoice(selectedVoice.name)
                    ttsManager.updateLanguage(action.language)
                }

                is TTSSettingAction.UpdatePitch -> {
                    datastoreUseCase.setTTSPitch(action.pitch)
                    ttsManager.updatePitch(action.pitch)
                }

                is TTSSettingAction.UpdateSpeed -> {
                    datastoreUseCase.setTTSSpeed(action.speed)
                    ttsManager.updateSpeed(action.speed)
                }

                is TTSSettingAction.UpdateVoice -> {
                    datastoreUseCase.setTTSVoice(action.voice.name)
                    ttsManager.updateVoice(action.voice)
                }

                is TTSSettingAction.UpdateEngine -> {
                    datastoreUseCase.setTTSEngine(action.enginePackage)
                }

                TTSSettingAction.PickVieNeu -> {
                    if (ttsManager.isVieNeuInstalled()) {
                        // Engine first: while the stored voice is still an Android one, the settings screen would replace
                        // a VieNeu name it cannot find among Android voices.
                        datastoreUseCase.setTTSEngine(TTSManager.VIENEU_ENGINE)
                        datastoreUseCase.setTTSVoice(ttsManager.vieNeuVoices().first().name)
                    } else {
                        VieNeuDownloadWorker.enqueue(application)
                    }
                }

                is TTSSettingAction.UpdateVieNeuVoice -> {
                    datastoreUseCase.setTTSVoice(action.voice.name)
                    ttsManager.updateVieNeuVoice(action.voice.name)
                }

                is TTSSettingAction.UpdateScreenType -> {
                    _state.update { it.copy(selectedScreenType = action.screenType) }
                }
            }
        }
    }
}