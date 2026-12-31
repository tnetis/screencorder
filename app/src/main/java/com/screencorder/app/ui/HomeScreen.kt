package com.screencorder.app.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.screencorder.app.R
import com.screencorder.app.data.AudioSourceMode
import com.screencorder.app.data.FrameRate
import com.screencorder.app.data.RecordingItem
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.ResolutionMode
import com.screencorder.app.data.VideoCodec
import com.screencorder.app.recording.EncoderCapabilities
import com.screencorder.app.recording.RecordingService
import java.util.Locale

/**
 * Phase-3 controls screen, modelled on the system screen-recorder settings
 * page: a list of parameters (title + description + current value with a
 * dropdown selector), then recording options with switches, the record
 * controls and the local recordings list.
 */
@Composable
fun HomeScreen(
    settings: RecordingSettings,
    isRecording: Boolean,
    isPaused: Boolean,
    recordings: List<RecordingItem>,
    message: String?,
    onSettingsChange: (RecordingSettings) -> Unit,
    onRecord: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onPlay: (RecordingItem) -> Unit,
    onShare: (RecordingItem) -> Unit,
    onDelete: (RecordingItem) -> Unit,
    onRefreshRecordings: () -> Unit,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val metrics = context.resources.displayMetrics

    fun resolutionSize(mode: ResolutionMode): String {
        val (w, h) = EncoderCapabilities.fitSize(metrics.widthPixels, metrics.heightPixels, mode)
        return "${w}×${h}"
    }

    val summarySize = EncoderCapabilities.fitSize(
        metrics.widthPixels,
        metrics.heightPixels,
        settings.resolution,
    )
    val summaryText = settings.summaryLine(summarySize.first, summarySize.second)

    Scaffold(
        modifier = modifier,
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 3.dp) {
                Column(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (isRecording) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Los cambios se aplican a la próxima grabación",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = onRecord,
                        enabled = !isRecording,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_stat_record),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Grabar pantalla")
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Button(
                            onClick = { if (isPaused) onResume() else onPause() },
                            enabled = isRecording,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (isPaused) {
                                        R.drawable.ic_floating_play
                                    } else {
                                        R.drawable.ic_floating_pause
                                    },
                                ),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isPaused) "Reanudar" else "Pausar")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = onStop,
                            enabled = isRecording,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_floating_stop),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Detener")
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
        Icon(
            painter = painterResource(R.drawable.ic_arrow_back),
            contentDescription = "Atrás",
            tint = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .clickable { onBack() }
                .padding(8.dp)
                .size(24.dp),
        )
        Text(
            text = "Grabadora de pantalla",
            style = MaterialTheme.typography.headlineLarge,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Surface(
            shape = RoundedCornerShape(50),
            color = if (isRecording) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ) {
            Text(
                text = when {
                    isRecording && isPaused -> "Grabación en pausa"
                    isRecording -> "Grabando…"
                    else -> "Listo para grabar"
                },
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = if (isRecording) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        SectionHeader("Parámetros de grabación")

        SettingRow(
            iconRes = R.drawable.ic_param_resolution,
            title = "Resolución",
            description = "Videos con mayor resolución se ven más nítidos",
            value = resolutionSize(settings.resolution),
            options = ResolutionMode.entries,
            selected = settings.resolution,
            optionLabel = { "${it.label} · ${resolutionSize(it)}" },
            onSelect = { onSettingsChange(settings.copy(resolution = it)) },
        )
        SettingRow(
            iconRes = R.drawable.ic_param_quality,
            title = "Calidad de video",
            description = "Mayor calidad significa archivos más pesados",
            value = "${settings.videoBitrateMbps} Mbps",
            options = RecordingSettings.VIDEO_BITRATE_PRESETS_MBPS,
            selected = settings.videoBitrateMbps,
            optionLabel = { "$it Mbps" },
            onSelect = { onSettingsChange(settings.copy(videoBitrateMbps = it)) },
        )
        SettingRow(
            iconRes = R.drawable.ic_param_codec,
            title = "Códec de video",
            description = "H.265 ocupa menos con igual calidad; H.264 es más compatible",
            value = settings.codec.label,
            options = VideoCodec.entries,
            selected = settings.codec,
            optionLabel = { it.label },
            onSelect = { onSettingsChange(settings.copy(codec = it)) },
        )
        SettingRow(
            iconRes = R.drawable.ic_param_sound,
            title = "Fuente del sonido",
            description = "Sonidos del sistema o micrófono",
            value = settings.audioSource.label,
            options = AudioSourceMode.entries,
            selected = settings.audioSource,
            optionLabel = { it.label },
            onSelect = { onSettingsChange(settings.copy(audioSource = it)) },
            valueHighlighted = settings.usesAudio,
        )
        if (settings.usesAudio) {
            SettingRow(
                iconRes = R.drawable.ic_param_audio_quality,
                title = "Calidad de audio",
                description = "Mayor calidad significa archivos más pesados",
                value = "${settings.audioBitrateKbps} kbps",
                options = RecordingSettings.AUDIO_BITRATE_PRESETS_KBPS,
                selected = settings.audioBitrateKbps,
                optionLabel = { "$it kbps" },
                onSelect = { onSettingsChange(settings.copy(audioBitrateKbps = it)) },
            )
        }
        if (settings.audioSource == AudioSourceMode.INTERNAL) {
            Text(
                text = "Algunas apps bloquean la captura de su audio; en ese caso esa app se grabará en silencio.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        SettingRow(
            iconRes = R.drawable.ic_param_framerate,
            title = "Tasa de fotogramas",
            description = "Una tasa de fotogramas más alta reduce el desenfoque del movimiento",
            value = "${settings.frameRate.fps} fps",
            options = FrameRate.entries,
            selected = settings.frameRate,
            optionLabel = { "${it.fps} fps" },
            onSelect = { onSettingsChange(settings.copy(frameRate = it)) },
        )

        Text(
            text = "Tamaño estimado: " +
                String.format(Locale.US, "%.1f", settings.estimatedMegabytesPerMinute()) +
                " MB por minuto",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(vertical = 4.dp),
        )

        Spacer(modifier = Modifier.height(12.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(12.dp))
        SectionHeader("Opciones de grabación")
        SwitchRow(
            iconRes = R.drawable.ic_param_lock,
            title = "Bloquear la pantalla para finalizar",
            description = "Terminar la grabación y guardarla al bloquear la pantalla",
            checked = settings.stopOnScreenOff,
            onCheckedChange = { onSettingsChange(settings.copy(stopOnScreenOff = it)) },
        )
        SwitchRow(
            iconRes = R.drawable.ic_param_floating,
            title = "Mostrar control flotante",
            description = "Cápsula para grabar sin abrir la app (se oculta al grabar para no salir en el video)",
            checked = settings.showFloatingControls,
            onCheckedChange = { enabled ->
                onSettingsChange(settings.copy(showFloatingControls = enabled))
                if (enabled && !Settings.canDrawOverlays(context)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.packageName),
                    )
                    try {
                        context.startActivity(intent)
                    } catch (_: Exception) {
                        // No settings app available: overlay stays hidden.
                    }
                } else if (enabled) {
                    try {
                        ContextCompat.startForegroundService(
                            context,
                            Intent(context, RecordingService::class.java).setAction(
                                RecordingService.ACTION_SHOW_CAPSULE,
                            ),
                        )
                    } catch (_: Exception) {
                        // Capsule will open next time from the QS tile.
                    }
                }
            },
        )

        if (message != null) {
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
        SectionTitle("Mis grabaciones")
        OutlinedButton(
            onClick = onRefreshRecordings,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Actualizar lista")
        }
        if (recordings.isEmpty()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Todavía no hay grabaciones guardadas.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            recordings.forEach { item ->
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${formatDuration(item.durationMs)} · ${formatSize(item.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(modifier = Modifier.fillMaxWidth()) {
                    TextButton(onClick = { onPlay(item) }) { Text("Reproducir") }
                    TextButton(onClick = { onShare(item) }) { Text("Compartir") }
                    TextButton(onClick = { onDelete(item) }) { Text("Borrar") }
                }
            }
        }
        }
    }
}

private fun formatDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1_000).coerceAtLeast(0L)
    val hours = totalSeconds / 3_600
    val minutes = (totalSeconds % 3_600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

private fun formatSize(sizeBytes: Long): String {
    if (sizeBytes <= 0L) return "—"
    return String.format(Locale.US, "%.1f MB", sizeBytes / 1_000_000.0)
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 6.dp),
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(modifier = Modifier.height(8.dp))
}

/** List row in the system-recorder style: title + description left, value + selector right. */
@Composable
private fun <T> SettingRow(
    iconRes: Int,
    title: String,
    description: String,
    value: String,
    options: List<T>,
    selected: T,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
    valueHighlighted: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = true }
                .padding(vertical = 12.dp),
        ) {
            // Decorative glyph next to its text label (HIG: alternative
            // labels only where the icon carries meaning on its own).
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (valueHighlighted) FontWeight.SemiBold else FontWeight.Normal,
                color = if (valueHighlighted) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                painter = painterResource(R.drawable.ic_unfold_more),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(optionLabel(option)) },
                    onClick = {
                        onSelect(option)
                        expanded = false
                    },
                    trailingIcon = if (option == selected) {
                        {
                            Icon(
                                painter = painterResource(R.drawable.ic_check),
                                contentDescription = "Seleccionado",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

@Composable
private fun SwitchRow(
    iconRes: Int,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 12.dp),
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
