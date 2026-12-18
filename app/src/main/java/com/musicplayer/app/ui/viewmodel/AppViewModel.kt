package com.musicplayer.app.ui.viewmodel

import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

@HiltViewModel
class AppViewModel @Inject constructor() : ViewModel() {
    private val _isGlassMode = MutableStateFlow(false)
    val isGlassMode: StateFlow<Boolean> = _isGlassMode.asStateFlow()

    // Full-screen live blur is expensive on mid-range GPUs (F15 / Y200); off by default,
    // still available from Settings.
    private val _useBlurredBackground = MutableStateFlow(false)
    val useBlurredBackground: StateFlow<Boolean> = _useBlurredBackground.asStateFlow()

    private val _fontWeightScale = MutableStateFlow(1f)
    val fontWeightScale: StateFlow<Float> = _fontWeightScale.asStateFlow()

    fun toggleGlassMode() {
        _isGlassMode.value = !_isGlassMode.value
    }

    fun toggleBlurredBackground() {
        _useBlurredBackground.value = !_useBlurredBackground.value
    }

    fun setFontWeightScale(scale: Float) {
        _fontWeightScale.value = scale
    }
}
