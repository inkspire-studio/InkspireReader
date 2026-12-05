package com.inkspire.ebookreader.ui.bookcontent.bottombar.autoscroll

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class BottomBarAutoScrollViewModel: ViewModel() {
    private val _state = MutableStateFlow(BottomBarAutoScrollState())
    val state: StateFlow<BottomBarAutoScrollState> = _state.asStateFlow()

    fun onAction(action: BottomBarAutoScrollAction) {
        when (action) {
            BottomBarAutoScrollAction.ChangeSettingVisibility -> {
                _state.update { it.copy(settingVisibility = !it.settingVisibility) }
            }
        }
    }
}