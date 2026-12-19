package com.example.livemic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LiveMicTheme {
                val vm: MainViewModel = viewModel()
                LiveMicScreen(vm)
            }
        }
    }
}

// =========================================================================
//  Tema
// =========================================================================

@Composable
fun LiveMicTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

// =========================================================================
//  Ana ekran
// =========================================================================

private fun hasPermission(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

@Composable
fun LiveMicScreen(vm: MainViewModel) {
    val state by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Ekran açık kalsın (yalnızca aktarım sürerken)
    SideEffect { view.keepScreenOn = state.running && state.keepScreenOn }
    DisposableEffect(Unit) { onDispose { view.keepScreenOn = false } }

    // VU metre: yalnızca ekran görünürken ve aktarım sürerken periyodik okunur
    var levelDb by remember { mutableFloatStateOf(AudioPassThroughEngine.SILENCE_DB) }
    LaunchedEffect(state.running) {
        if (state.running) {
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    levelDb = vm.readLevelDb()
                    delay(50)
                }
            }
        } else {
            levelDb = AudioPassThroughEngine.SILENCE_DB
        }
    }

    // İzinler
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasPermission(context, Manifest.permission.RECORD_AUDIO)) {
            vm.onStartRequested()
        } else {
            vm.onPermissionDenied()
        }
    }

    fun requestStart() {
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }.filter { !hasPermission(context, it) }

        if (needed.isEmpty()) vm.onStartRequested()
        else permissionLauncher.launch(needed.toTypedArray())
    }

    var settingsExpanded by rememberSaveable { mutableStateOf(false) }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                "Canlı Mikrofon",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold
            )

            // Mesajlar
            state.error?.let { MessageCard(it, isError = true, onDismiss = vm::dismissMessages) }
            state.notice?.let { MessageCard(it, isError = false, onDismiss = vm::dismissMessages) }

            // Büyük Başlat / Durdur düğmesi
            PowerButton(
                running = state.running,
                onClick = { if (state.running) vm.stopStreaming() else requestStart() }
            )

            Text(
                if (state.running) "Canlı aktarım açık" else "Aktarım kapalı",
                style = MaterialTheme.typography.titleMedium
            )

            // Seviye göstergesi
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Mikrofon seviyesi", style = MaterialTheme.typography.labelLarge)
                    Text(
                        if (state.running) "${levelDb.roundToInt()} dB" else "—",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
                LevelMeter(levelDb = levelDb, active = state.running)
            }

            // Sessize al
            val muteModifier = Modifier.fillMaxWidth().height(52.dp)
            if (state.muted) {
                Button(onClick = vm::toggleMute, modifier = muteModifier) {
                    Text("Sessiz — Sesi Aç")
                }
            } else {
                FilledTonalButton(onClick = vm::toggleMute, modifier = muteModifier) {
                    Text("Sessize Al")
                }
            }

            // Kazanç
            Column(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Ses yükseltme (kazanç)", style = MaterialTheme.typography.labelLarge)
                    Text("%${state.gainPercent}", style = MaterialTheme.typography.labelLarge)
                }
                Slider(
                    value = state.gainPercent.toFloat(),
                    onValueChange = { vm.setGainPercent(it.roundToInt()) },
                    valueRange = 0f..200f
                )
                if (state.gainPercent > 100) {
                    Text(
                        "%100 üzeri değerlerde bozulmayı önlemek için yumuşak sınırlayıcı devrededir.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Aktif çıkış
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer
                )
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("Aktif çıkış", style = MaterialTheme.typography.labelMedium)
                    Text(
                        state.activeOutputLabel,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Ses ayarları (açılır/kapanır)
            Card(modifier = Modifier.fillMaxWidth()) {
                Column {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { settingsExpanded = !settingsExpanded }
                            .padding(16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Ses Ayarları", style = MaterialTheme.typography.titleMedium)
                        Text(if (settingsExpanded) "▲" else "▼")
                    }
                    AnimatedVisibility(settingsExpanded) {
                        SettingsSection(state, vm)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    if (state.showSpeakerWarning) {
        AlertDialog(
            onDismissRequest = vm::dismissSpeakerWarning,
            title = { Text("Çınlama uyarısı") },
            text = {
                Text("Telefon hoparlörü kullanılırken çınlama olabilir, harici hoparlör/kulaklık önerilir.")
            },
            confirmButton = {
                TextButton(onClick = vm::confirmSpeakerWarning) { Text("Yine de başlat") }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissSpeakerWarning) { Text("Vazgeç") }
            }
        )
    }
}

// =========================================================================
//  Bileşenler
// =========================================================================

@Composable
private fun PowerButton(running: Boolean, onClick: () -> Unit) {
    val idleColor = MaterialTheme.colorScheme.primary
    val activeColor = Color(0xFFD32F2F)
    val color by animateColorAsState(if (running) activeColor else idleColor, label = "powerColor")

    val transition = rememberInfiniteTransition(label = "pulse")
    val pulse by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1.16f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    Box(modifier = Modifier.size(240.dp), contentAlignment = Alignment.Center) {
        if (running) {
            Box(
                Modifier
                    .size(190.dp)
                    .scale(pulse)
                    .clip(CircleShape)
                    .background(color.copy(alpha = 0.25f))
            )
        }
        Box(
            modifier = Modifier
                .size(190.dp)
                .clip(CircleShape)
                .background(color)
                .clickable(role = Role.Button, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Text(
                if (running) "DURDUR" else "BAŞLAT",
                color = Color.White,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun LevelMeter(levelDb: Float, active: Boolean) {
    val target = if (active) ((levelDb + 60f) / 60f).coerceIn(0f, 1f) else 0f
    val fraction by animateFloatAsState(target, tween(60), label = "vu")
    val trackColor = MaterialTheme.colorScheme.surfaceVariant

    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(18.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(trackColor)
    ) {
        if (fraction > 0f) {
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color(0xFF2E7D32), Color(0xFF66BB6A), Color(0xFFFFC107), Color(0xFFD32F2F)),
                    startX = 0f,
                    endX = size.width
                ),
                size = Size(size.width * fraction, size.height)
            )
        }
    }
}

@Composable
private fun MessageCard(text: String, isError: Boolean, onDismiss: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isError) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.tertiaryContainer
        )
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onDismiss) { Text("Tamam") }
        }
    }
}

@Composable
private fun SettingsSection(state: UiState, vm: MainViewModel) {
    val cfg = state.config
    Column(
        Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        HorizontalDivider()

        SectionTitle("Ses efektleri")
        SwitchRow("Eko engelleme", null, cfg.echoCancel, state.aecAvailable, vm::setEchoCancel)
        SwitchRow("Gürültü azaltma", null, cfg.noiseSuppress, state.nsAvailable, vm::setNoiseSuppress)
        SwitchRow("Otomatik kazanç", null, cfg.autoGain, state.agcAvailable, vm::setAutoGain)

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SectionTitle("Çalışma modu")
        OptionRow(
            selected = cfg.mode == AudioPassThroughEngine.Mode.QUALITY,
            title = "Kalite / Müzik Modu",
            subtitle = "Bluetooth A2DP hoparlörlerle uyumlu, yüksek ses kalitesi. Doğal olarak hafif gecikme olabilir.",
            onClick = { vm.setMode(AudioPassThroughEngine.Mode.QUALITY) }
        )
        OptionRow(
            selected = cfg.mode == AudioPassThroughEngine.Mode.LOW_LATENCY,
            title = "İletişim / Düşük Gecikme Modu",
            subtitle = "Daha düşük gecikmeli yönlendirme. Bluetooth'ta ses kalitesi arama kalitesine düşebilir.",
            onClick = { vm.setMode(AudioPassThroughEngine.Mode.LOW_LATENCY) }
        )

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SectionTitle("Çıkış cihazı")
        OptionRow(
            selected = cfg.outputId == null,
            title = "Otomatik",
            subtitle = null,
            onClick = { vm.selectOutput(null) }
        )
        state.outputs.forEach { ep ->
            OptionRow(
                selected = cfg.outputId == ep.id,
                title = ep.label,
                subtitle = null,
                onClick = { vm.selectOutput(ep.id) }
            )
        }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SectionTitle("Mikrofon kaynağı")
        OptionRow(
            selected = cfg.inputId == null,
            title = "Cihaz mikrofonu (varsayılan)",
            subtitle = null,
            onClick = { vm.selectInput(null) }
        )
        state.inputs
            .filter { it.type != AudioDeviceInfo.TYPE_BUILTIN_MIC }
            .forEach { ep ->
                OptionRow(
                    selected = cfg.inputId == ep.id,
                    title = ep.label,
                    subtitle = null,
                    onClick = { vm.selectInput(ep.id) }
                )
            }

        HorizontalDivider(Modifier.padding(vertical = 8.dp))
        SwitchRow(
            title = "Ekran açık kalsın",
            subtitle = "Yalnızca aktarım sürerken uygulanır.",
            checked = state.keepScreenOn,
            enabled = true,
            onChange = vm::setKeepScreenOn
        )

        if (state.running) {
            OutlinedButton(
                onClick = vm::stopStreaming,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
            ) { Text("Aktarımı durdur") }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
    )
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
            )
            val sub = if (!enabled) "Bu cihazda desteklenmiyor" else subtitle
            if (sub != null) {
                Text(
                    sub,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(checked = checked && enabled, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun OptionRow(
    selected: Boolean,
    title: String,
    subtitle: String?,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
