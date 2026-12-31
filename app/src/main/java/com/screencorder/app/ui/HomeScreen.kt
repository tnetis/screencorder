package com.screencorder.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.screencorder.app.R
import com.screencorder.app.data.AudioSourceMode
import com.screencorder.app.data.FrameRate
import com.screencorder.app.data.RecordingItem
import com.screencorder.app.data.RecordingSettings
import com.screencorder.app.data.ResolutionMode
import com.screencorder.app.data.VideoCodec
import java.util.Locale

/**
 * Minimal Phase-2 controls screen. Settings are applied immediately when
 * tapped (and persisted by the caller); recording itself is delegated to
 * the foreground service.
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
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = when {
                isRecording && isPaused -> "Grabación en pausa"
                isRecording -> "Grabando…"
                else -> "Listo para grabar"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (isRecording) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(modifier = Modifier.height(20.dp))

        SectionTitle("Velocidad de fotogramas")
        OptionRow(
            options = FrameRate.entries,
            selected = settings.frameRate,
            label = { it.label },
        ) { onSettingsChange(settings.copy(frameRate = it)) }

        Spacer(modifier = Modifier.height(16.dp))
        SectionTitle("Bitrate de video")
        RecordingSettings.VIDEO_BITRATE_PRESETS_MBPS.chunked(3).forEach { chunk ->
            OptionRow(
                options = chunk,
                selected = settings.videoBitrateMbps,
                label = { "$it Mbps" },
            ) { onSettingsChange(settings.copy(videoBitrateMbps = it)) }
            Spacer(modifier = Modifier.height(8.dp))
        }

        Spacer(modifier = Modifier.height(8.dp))
        SectionTitle("Resolución")
        OptionRow(
            options = ResolutionMode.entries,
            selected = settings.resolution,
            label = { it.label },
        ) { onSettingsChange(settings.copy(resolution = it)) }

        Spacer(modifier = Modifier.height(16.dp))
        SectionTitle("Códec de video")
        OptionRow(
            options = VideoCodec.entries,
            selected = settings.codec,
            label = { it.label },
        ) { onSettingsChange(settings.copy(codec = it)) }

        Spacer(modifier = Modifier.height(16.dp))
        SectionTitle("Audio")
        OptionRow(
            options = AudioSourceMode.entries,
            selected = settings.audioSource,
            label = { it.label },
        ) { onSettingsChange(settings.copy(audioSource = it)) }

        if (settings.usesAudio) {
            Spacer(modifier = Modifier.height(16.dp))
            SectionTitle("Bitrate de audio")
            OptionRow(
                options = RecordingSettings.AUDIO_BITRATE_PRESETS_KBPS,
                selected = settings.audioBitrateKbps,
                label = { "$it kbps" },
            ) { onSettingsChange(settings.copy(audioBitrateKbps = it)) }
        }
        if (settings.audioSource == AudioSourceMode.INTERNAL) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Algunas apps bloquean la captura de su audio; en ese caso esa app se grabará en silencio.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = "Tamaño estimado: " +
                String.format(Locale.US, "%.1f", settings.estimatedMegabytesPerMinute()) +
                " MB por minuto",
            style = MaterialTheme.typography.bodyMedium,
        )

        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onRecord,
            enabled = !isRecording,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Grabar pantalla")
        }
        Spacer(modifier = Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { if (isPaused) onResume() else onPause() },
                enabled = isRecording,
                modifier = Modifier.weight(1f),
            ) {
                Text(if (isPaused) "Reanudar" else "Pausar")
            }
            Spacer(modifier = Modifier.width(8.dp))
            OutlinedButton(
                onClick = onStop,
                enabled = isRecording,
                modifier = Modifier.weight(1f),
            ) {
                Text("Detener")
            }
        }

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
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    Spacer(modifier = Modifier.height(8.dp))
}

@Composable
private fun <T> OptionRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        options.forEachIndexed { index, option ->
            if (index > 0) {
                Spacer(modifier = Modifier.padding(horizontal = 4.dp))
            }
            val isSelected = option == selected
            Button(
                onClick = { onSelect(option) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isSelected) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    contentColor = if (isSelected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                ),
                modifier = Modifier.weight(1f),
            ) {
                Text(text = label(option), maxLines = 1)
            }
        }
    }
}
