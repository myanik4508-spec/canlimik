package com.example.livemic

import android.app.Application
import android.media.AudioDeviceInfo
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class UiState(
    val running: Boolean = false,
    val muted: Boolean = false,
    val gainPercent: Int = 100,
    val outputs: List<AudioPassThroughEngine.Endpoint> = emptyList(),
    val inputs: List<AudioPassThroughEngine.Endpoint> = emptyList(),
    val config: AudioPassThroughEngine.Config = AudioPassThroughEngine.Config(),
    val activeOutputLabel: String = "Sistem varsayılanı",
    val keepScreenOn: Boolean = false,
    val showSpeakerWarning: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val aecAvailable: Boolean = true,
    val nsAvailable: Boolean = true,
    val agcAvailable: Boolean = true
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = AudioPassThroughEngine.get(application)

    private val _ui = MutableStateFlow(
        UiState(
            running = engine.isRunning.value,
            muted = engine.muted,
            gainPercent = (engine.gain * 100f).toInt(),
            outputs = engine.outputs.value,
            inputs = engine.inputs.value,
            config = engine.config.value,
            aecAvailable = engine.aecAvailable,
            nsAvailable = engine.nsAvailable,
            agcAvailable = engine.agcAvailable
        )
    )
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    init {
        engine.startDeviceMonitoring()

        viewModelScope.launch {
            engine.isRunning.collect { r -> _ui.update { it.copy(running = r) } }
        }
        viewModelScope.launch {
            engine.outputs.collect { o ->
                _ui.update { it.copy(outputs = o, activeOutputLabel = currentLabel()) }
            }
        }
        viewModelScope.launch {
            engine.inputs.collect { i -> _ui.update { it.copy(inputs = i) } }
        }
        viewModelScope.launch {
            engine.config.collect { c ->
                _ui.update { it.copy(config = c, activeOutputLabel = currentLabel()) }
            }
        }
        viewModelScope.launch {
            engine.error.collect { e -> _ui.update { it.copy(error = e) } }
        }
        viewModelScope.launch {
            engine.notice.collect { n -> _ui.update { it.copy(notice = n) } }
        }
    }

    private fun currentLabel(): String = engine.resolveOutput()?.label ?: "Sistem varsayılanı"

    /** Arayüz VU metre için periyodik okur (ses döngüsünde tahsis yapmamak için akış değil alan). */
    fun readLevelDb(): Float = engine.levelDb

    // ---- Başlat / durdur ----

    fun onStartRequested() {
        if (engine.isRunning.value) return
        _ui.update { it.copy(error = null) }
        val out = engine.resolveOutput()
        if (out == null || out.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
            _ui.update { it.copy(showSpeakerWarning = true) }
        } else {
            beginService()
        }
    }

    fun confirmSpeakerWarning() {
        _ui.update { it.copy(showSpeakerWarning = false) }
        beginService()
    }

    fun dismissSpeakerWarning() {
        _ui.update { it.copy(showSpeakerWarning = false) }
    }

    fun stopStreaming() {
        MicForegroundService.stop(getApplication())
    }

    fun onPermissionDenied() {
        _ui.update {
            it.copy(error = "Mikrofon izni olmadan canlı aktarım yapılamaz. Lütfen uygulama ayarlarından izin verin.")
        }
    }

    private fun beginService() {
        MicForegroundService.start(getApplication())
    }

    // ---- Kontroller ----

    fun toggleMute() {
        val m = !engine.muted
        engine.muted = m
        _ui.update { it.copy(muted = m) }
    }

    fun setGainPercent(percent: Int) {
        val p = percent.coerceIn(0, 200)
        engine.gain = p / 100f
        _ui.update { it.copy(gainPercent = p) }
    }

    fun setKeepScreenOn(on: Boolean) = _ui.update { it.copy(keepScreenOn = on) }

    fun setMode(mode: AudioPassThroughEngine.Mode) = engine.updateConfig { it.copy(mode = mode) }
    fun selectOutput(id: Int?) = engine.updateConfig { it.copy(outputId = id) }
    fun selectInput(id: Int?) = engine.updateConfig { it.copy(inputId = id) }
    fun setEchoCancel(on: Boolean) = engine.updateConfig { it.copy(echoCancel = on) }
    fun setNoiseSuppress(on: Boolean) = engine.updateConfig { it.copy(noiseSuppress = on) }
    fun setAutoGain(on: Boolean) = engine.updateConfig { it.copy(autoGain = on) }

    fun dismissMessages() = _ui.update { it.copy(error = null, notice = null) }

    override fun onCleared() {
        engine.stopDeviceMonitoring()
        super.onCleared()
    }
}
