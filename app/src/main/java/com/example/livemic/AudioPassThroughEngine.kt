package com.example.livemic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Arayüzden bağımsız ses motoru: AudioRecord -> (kazanç + soft limiter) -> AudioTrack.
 * Yaşam döngüsünü MicForegroundService yönetir.
 */
class AudioPassThroughEngine private constructor(private val appContext: Context) {

    enum class Mode { QUALITY, LOW_LATENCY }

    data class Config(
        val mode: Mode = Mode.QUALITY,
        val outputId: Int? = null,      // null = otomatik
        val inputId: Int? = null,       // null = cihaz mikrofonu (varsayılan)
        val echoCancel: Boolean = true,
        val noiseSuppress: Boolean = true,
        val autoGain: Boolean = false
    )

    data class Endpoint(
        val id: Int,
        val label: String,
        val type: Int,
        val info: AudioDeviceInfo
    )

    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val monitorLock = Any()
    private var monitorCount = 0

    // ---- Dışarıya açılan durumlar ----
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _config = MutableStateFlow(Config())
    val config: StateFlow<Config> = _config.asStateFlow()

    private val _outputs = MutableStateFlow<List<Endpoint>>(emptyList())
    val outputs: StateFlow<List<Endpoint>> = _outputs.asStateFlow()

    private val _inputs = MutableStateFlow<List<Endpoint>>(emptyList())
    val inputs: StateFlow<List<Endpoint>> = _inputs.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    /** 0.0 - 2.0 (%0 - %200). Ses döngüsü doğrudan okur. */
    @Volatile var gain: Float = 1f
    @Volatile var muted: Boolean = false

    /** Giriş (mikrofon) seviyesi, dBFS. Mute/kazançtan bağımsızdır. Arayüz periyodik okur. */
    @Volatile var levelDb: Float = SILENCE_DB
        private set

    val aecAvailable: Boolean = AcousticEchoCanceler.isAvailable()
    val nsAvailable: Boolean = NoiseSuppressor.isAvailable()
    val agcAvailable: Boolean = AutomaticGainControl.isAvailable()

    // ---- Çalışma zamanı kaynakları ----
    @Volatile private var loopActive = false
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null
    private var activeOutputId: Int? = null

    // Yönlendirme (iletişim modu) durumu
    private var commActive = false
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var scoStarted = false

    private val bleTypes: Set<Int> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER)
        } else emptySet()

    private val wiredTypes: Set<Int> = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE
    )

    // =====================================================================
    //  Genel API
    // =====================================================================

    fun start(): Boolean = synchronized(lock) {
        if (_isRunning.value) return@synchronized true
        _error.value = null
        _notice.value = null
        if (!startInternal()) return@synchronized false
        _isRunning.value = true
        true
    }

    fun stop() {
        synchronized(lock) {
            teardown()
            _isRunning.value = false
        }
    }

    fun reportError(message: String) {
        _error.value = message
    }

    fun updateConfig(transform: (Config) -> Config) {
        synchronized(lock) {
            val old = _config.value
            val new = transform(old)
            if (old == new) return@synchronized
            _config.value = new
            if (!_isRunning.value) return@synchronized
            if (old.mode != new.mode || old.outputId != new.outputId || old.inputId != new.inputId) {
                restartLocked()
            } else {
                applyEffects()
            }
        }
    }

    fun startDeviceMonitoring() {
        synchronized(monitorLock) {
            if (monitorCount++ == 0) {
                audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
            }
        }
        refreshDevices()
    }

    fun stopDeviceMonitoring() {
        synchronized(monitorLock) {
            if (monitorCount > 0 && --monitorCount == 0) {
                audioManager.unregisterAudioDeviceCallback(deviceCallback)
            }
        }
    }

    /** Şu anki ayarlara göre sesin gideceği çıkış (uyarı ve etiket için). */
    fun resolveOutput(): Endpoint? {
        val cfg = _config.value
        val list = _outputs.value
        cfg.outputId?.let { id -> list.firstOrNull { it.id == id }?.let { return it } }
        return list.minByOrNull { rank(it.type, cfg.mode) }
    }

    private fun resolveInput(): Endpoint? {
        val id = _config.value.inputId ?: return null
        return _inputs.value.firstOrNull { it.id == id }
    }

    // =====================================================================
    //  Başlatma / durdurma
    // =====================================================================

    private fun restartLocked() {
        teardown()
        if (!startInternal()) {
            _isRunning.value = false
        }
    }

    /** lock tutulurken çağrılır. */
    private fun startInternal(): Boolean {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            _error.value = "Mikrofon izni verilmedi."
            return false
        }

        refreshDevices()
        val cfg = _config.value

        val sampleRate = audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()?.takeIf { it > 0 } ?: 48000
        val burst = (audioManager
            .getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            ?.toIntOrNull()?.takeIf { it > 0 } ?: 256).coerceIn(64, 1024)

        val chunkFrames = burst
        val chunkBytes = chunkFrames * BYTES_PER_FRAME

        val minIn = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val minOut = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minIn <= 0 || minOut <= 0) {
            _error.value = "Bu cihazda ses formatı desteklenmiyor."
            return false
        }

        val recBytes = maxOf(minIn, chunkBytes * 4)
        val initialTrackBytes = maxOf(minOut, chunkBytes * 2)
        val trackCapacityBytes = initialTrackBytes * 4   // underrun durumunda büyümeye izin ver

        val outEndpoint = resolveOutput()
        val outDev = outEndpoint?.info
        val inDev = resolveInput()?.info
        activeOutputId = outEndpoint?.id

        applyRouting(inDev, outDev)

        try {
            val low = cfg.mode == Mode.LOW_LATENCY

            val rec = AudioRecord.Builder()
                .setAudioSource(
                    if (low) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                    else MediaRecorder.AudioSource.MIC
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                )
                .setBufferSizeInBytes(recBytes)
                .build()
            record = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                _error.value = "Mikrofon başlatılamadı. Başka bir uygulama kullanıyor olabilir."
                teardown()
                return false
            }
            if (inDev != null) rec.setPreferredDevice(inDev)

            val trk = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(
                            if (low) AudioAttributes.USAGE_VOICE_COMMUNICATION
                            else AudioAttributes.USAGE_MEDIA
                        )
                        .setContentType(
                            if (low) AudioAttributes.CONTENT_TYPE_SPEECH
                            else AudioAttributes.CONTENT_TYPE_MUSIC
                        )
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(trackCapacityBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            track = trk
            if (trk.state != AudioTrack.STATE_INITIALIZED) {
                _error.value = "Ses çıkışı başlatılamadı."
                teardown()
                return false
            }
            // Kısa başla; underrun görülürse döngü içinde adım adım büyütülür.
            trk.setBufferSizeInFrames(initialTrackBytes / BYTES_PER_FRAME)
            if (outDev != null) trk.setPreferredDevice(outDev)

            attachEffects(rec.audioSessionId)

            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                _error.value = "Mikrofon kaydı başlatılamadı."
                teardown()
                return false
            }

            val buffer = ShortArray(chunkFrames) // tek seferlik tahsis; döngüde yeni nesne yok
            trk.play()
            trk.write(buffer, 0, chunkFrames)    // sessiz ön doldurma (ilk underrun'u azaltır)

            loopActive = true
            val t = Thread({ runLoop(rec, trk, buffer, chunkFrames) }, "LiveMic-Audio")
            thread = t
            t.start()
            return true
        } catch (e: Exception) {
            _error.value = "Ses motoru başlatılamadı: ${e.message ?: "bilinmeyen hata"}"
            teardown()
            return false
        }
    }

    /** lock tutulurken çağrılır. Tüm kaynakları temiz biçimde serbest bırakır. */
    private fun teardown() {
        loopActive = false
        thread?.let { t ->
            if (t !== Thread.currentThread()) {
                try {
                    t.join(1000)
                } catch (_: InterruptedException) {
                }
            }
        }
        thread = null

        releaseEffects()

        record?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        record = null

        track?.let {
            try { it.pause() } catch (_: Exception) {}
            try { it.flush() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        track = null

        releaseRouting()
        levelDb = SILENCE_DB
        activeOutputId = null
    }

    // =====================================================================
    //  Ses döngüsü (URGENT_AUDIO önceliği, döngüde tahsis yok)
    // =====================================================================

    private fun runLoop(rec: AudioRecord, trk: AudioTrack, buf: ShortArray, chunk: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var iteration = 0
        var lastUnderruns = 0

        while (loopActive) {
            val n = rec.read(buf, 0, chunk)
            if (n < 0) {
                if (loopActive) fail("Mikrofon okunamadı (hata kodu $n).")
                return
            }
            if (n == 0) continue

            val g = if (muted) 0f else gain
            var sumSq = 0L

            for (i in 0 until n) {
                val s = buf[i].toInt()
                sumSq += (s * s).toLong()

                var x = s * INV_32768 * g
                val a = abs(x)
                if (a > KNEE) {
                    // Soft limiter: diz noktasından sonra asimptotik olarak 1.0'a yaklaşır.
                    val t = (a - KNEE) * INV_HEADROOM
                    val y = KNEE + HEADROOM * t / (1f + t)
                    x = if (x < 0f) -y else y
                }
                buf[i] = (x * 32767f).toInt().toShort()
            }

            val rms = sqrt(sumSq.toDouble() / n)
            levelDb = if (rms < 1.0) SILENCE_DB
            else (20.0 * log10(rms / 32768.0)).toFloat().coerceAtLeast(SILENCE_DB)

            val w = trk.write(buf, 0, n)
            if (w < 0) {
                if (loopActive) fail("Ses çıkışı kesildi (hata kodu $w).")
                return
            }

            // Underrun görülürse tamponu bir adım büyüt (kapasiteyi aşmadan).
            if ((iteration++ and 63) == 0) {
                val u = trk.underrunCount
                if (u > lastUnderruns) {
                    lastUnderruns = u
                    val cur = trk.bufferSizeInFrames
                    if (cur + chunk <= trk.bufferCapacityInFrames) {
                        trk.setBufferSizeInFrames(cur + chunk)
                    }
                }
            }
        }
    }

    private fun fail(message: String) {
        loopActive = false
        _error.value = message
        mainHandler.post { stop() }
    }

    // =====================================================================
    //  Ses efektleri
    // =====================================================================

    private fun attachEffects(sessionId: Int) {
        releaseEffects()
        val cfg = _config.value
        try {
            if (aecAvailable) {
                aec = AcousticEchoCanceler.create(sessionId)?.also { it.setEnabled(cfg.echoCancel) }
            }
        } catch (_: Exception) {
            aec = null
        }
        try {
            if (nsAvailable) {
                ns = NoiseSuppressor.create(sessionId)?.also { it.setEnabled(cfg.noiseSuppress) }
            }
        } catch (_: Exception) {
            ns = null
        }
        try {
            if (agcAvailable) {
                agc = AutomaticGainControl.create(sessionId)?.also { it.setEnabled(cfg.autoGain) }
            }
        } catch (_: Exception) {
            agc = null
        }
    }

    private fun applyEffects() {
        val cfg = _config.value
        try { aec?.setEnabled(cfg.echoCancel) } catch (_: Exception) {}
        try { ns?.setEnabled(cfg.noiseSuppress) } catch (_: Exception) {}
        try { agc?.setEnabled(cfg.autoGain) } catch (_: Exception) {}
    }

    private fun releaseEffects() {
        try { aec?.release() } catch (_: Exception) {}
        try { ns?.release() } catch (_: Exception) {}
        try { agc?.release() } catch (_: Exception) {}
        aec = null
        ns = null
        agc = null
    }

    // =====================================================================
    //  Yönlendirme (iletişim modu / Bluetooth)
    // =====================================================================

    @Suppress("DEPRECATION")
    private fun applyRouting(inDev: AudioDeviceInfo?, outDev: AudioDeviceInfo?) {
        val btMic = inDev != null && isBluetooth(inDev.type)
        val needComm = _config.value.mode == Mode.LOW_LATENCY || btMic
        if (!needComm) return

        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        commActive = true

        // Bluetooth mikrofon seçiliyse iletişim cihazı o olmalıdır (SCO/LE çift yönlü).
        val target = if (btMic) inDev else outDev
        if (btMic && outDev != null && !isBluetooth(outDev.type)) {
            _notice.value = "Bluetooth mikrofon kullanılırken ses çıkışı da Bluetooth cihaza yönlenir."
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (target != null) {
                val available = audioManager.availableCommunicationDevices
                val match = available.firstOrNull { it.id == target.id }
                    ?: available.firstOrNull {
                        isBluetooth(it.type) && isBluetooth(target.type) &&
                            it.address.isNotEmpty() && it.address == target.address
                    }
                val ok = match != null && audioManager.setCommunicationDevice(match)
                if (!ok) {
                    _notice.value = "Seçili cihaz iletişim modunda kullanılamıyor " +
                        "(A2DP hoparlörler genellikle desteklenmez). Sistem varsayılanı kullanılacak."
                }
            }
        } else {
            when {
                target != null && isBluetooth(target.type) -> {
                    if (audioManager.isBluetoothScoAvailableOffCall) {
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                        scoStarted = true
                    } else {
                        _notice.value = "Bu cihaz Bluetooth SCO bağlantısını desteklemiyor."
                    }
                }
                target?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ->
                    audioManager.isSpeakerphoneOn = true
                else -> audioManager.isSpeakerphoneOn = false
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseRouting() {
        if (!commActive) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                if (scoStarted) {
                    audioManager.isBluetoothScoOn = false
                    audioManager.stopBluetoothSco()
                }
                audioManager.isSpeakerphoneOn = false
            }
        } catch (_: Exception) {
        }
        try {
            audioManager.mode = previousAudioMode
        } catch (_: Exception) {
        }
        scoStarted = false
        commActive = false
    }

    // =====================================================================
    //  Cihaz tespiti
    // =====================================================================

    private fun isBluetooth(type: Int) =
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type in bleTypes

    private fun rank(type: Int, mode: Mode): Int = when {
        type in wiredTypes -> 0
        type in bleTypes -> 1
        type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> if (mode == Mode.QUALITY) 1 else 6
        type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> if (mode == Mode.LOW_LATENCY) 1 else 5
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 9
        else -> 10
    }

    private fun describe(d: AudioDeviceInfo, sink: Boolean): String? {
        val name = d.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        val type = d.type
        return when {
            type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> if (sink) "Telefon Hoparlörü" else null
            type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> if (!sink) "Cihaz mikrofonu" else null
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth: ${name ?: "Hoparlör/Kulaklık"} (A2DP)"
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth: ${name ?: "Hoparlör/Kulaklık"} (SCO)"
            type in bleTypes -> "Bluetooth: ${name ?: "Hoparlör/Kulaklık"} (LE)"
            type in wiredTypes -> "Kablolu Kulaklık/AUX" + (name?.let { ": $it" } ?: "")
            else -> null
        }
    }

    private fun refreshDevices() {
        _outputs.value = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .mapNotNull { d -> describe(d, true)?.let { Endpoint(d.id, it, d.type, d) } }
            .sortedBy { rank(it.type, Mode.QUALITY) }
        _inputs.value = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .mapNotNull { d -> describe(d, false)?.let { Endpoint(d.id, it, d.type, d) } }
            .distinctBy { it.label }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevices()
            handleRemoval()
        }
    }

    private fun handleRemoval() {
        synchronized(lock) {
            val cfg = _config.value
            val outGone = cfg.outputId != null && _outputs.value.none { it.id == cfg.outputId }
            val inGone = cfg.inputId != null && _inputs.value.none { it.id == cfg.inputId }

            if (outGone || inGone) {
                _config.value = cfg.copy(
                    outputId = if (outGone) null else cfg.outputId,
                    inputId = if (inGone) null else cfg.inputId
                )
                _notice.value = "Seçili cihazın bağlantısı kesildi; otomatik seçime dönüldü."
                if (_isRunning.value) restartLocked()
            } else if (_isRunning.value) {
                val active = activeOutputId
                if (active != null && _outputs.value.none { it.id == active }) {
                    _notice.value = "Aktif çıkış cihazı kesildi; yeni cihaza geçildi."
                    restartLocked()
                }
            }
        }
    }

    companion object {
        const val SILENCE_DB = -90f
        private const val BYTES_PER_FRAME = 2          // 16-bit mono
        private const val INV_32768 = 1f / 32768f
        private const val KNEE = 0.7f
        private const val HEADROOM = 1f - KNEE
        private const val INV_HEADROOM = 1f / HEADROOM

        @Volatile
        private var instance: AudioPassThroughEngine? = null

        fun get(context: Context): AudioPassThroughEngine =
            instance ?: synchronized(this) {
                instance ?: AudioPassThroughEngine(context.applicationContext).also { instance = it }
            }
    }
}
