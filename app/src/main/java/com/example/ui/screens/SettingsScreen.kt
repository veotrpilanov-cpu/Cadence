package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.SpeakerPhone
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.BorderStroke
import com.example.ai.KokoroModelState
import com.example.ai.NarrationTone
import com.example.ai.PocketSpeedProfile
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import com.example.data.ReaderPreferences
import com.example.data.VoiceMode
import com.example.ui.components.ThemeSwatchCard
import com.example.ui.theme.LocalCadenceColors
import com.example.ui.theme.NightBackground
import com.example.ui.theme.NightInk
import com.example.ui.theme.PaperBackground
import com.example.ui.theme.PaperInk
import com.example.ui.theme.ReadingTheme
import com.example.ui.theme.SepiaBackground
import com.example.ui.theme.SepiaInk
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    preferences: ReaderPreferences,
    cacheSizeBytes: Long,
    kokoroModelState: KokoroModelState,
    pocketModelState: KokoroModelState,
    kittenModelState: KokoroModelState,
    availablePocketVoices: List<PocketVoicePersona>,
    pocketDiagnostics: String,
    onSelectTheme: (ReadingTheme) -> Unit,
    onSelectVoiceMode: (VoiceMode) -> Unit,
    onSelectGeminiVoice: (GeminiVoicePersona) -> Unit,
    onSelectOfflineEngine: (OfflineNeuralEngine) -> Unit,
    onSelectKokoroVoice: (KokoroVoicePersona) -> Unit,
    onSelectPocketVoice: (PocketVoicePersona) -> Unit,
    onSelectPocketSpeedProfile: (PocketSpeedProfile) -> Unit,
    onSelectKittenVoice: (KittenVoicePersona) -> Unit,
    onSelectExpressiveness: (ExpressivenessLevel) -> Unit,
    onToggleTone: (NarrationTone) -> Unit,
    onToggleProsodyLens: (Boolean) -> Unit,
    onToggleAutoScroll: (Boolean) -> Unit,
    onToggleSinglePassLiveProsody: (Boolean) -> Unit,
    onToggleAllowAndroidFallback: (Boolean) -> Unit,
    onToggleAutoProcessKokoro: (Boolean) -> Unit,
    onDownloadEngine: (OfflineNeuralEngine) -> Unit,
    onCancelEngine: (OfflineNeuralEngine) -> Unit,
    onDeleteEngine: (OfflineNeuralEngine) -> Unit,
    onClearCache: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extraColors = LocalCadenceColors.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 22.dp)
            .padding(top = 16.dp, bottom = 104.dp)
    ) {
        Text(
            text = "Settings",
            style = MaterialTheme.typography.displaySmall,
            color = MaterialTheme.colorScheme.onBackground
        )
        Text(
            text = "Local library · No account required",
            style = MaterialTheme.typography.bodySmall,
            color = extraColors.secondaryText
        )

        Spacer(modifier = Modifier.height(22.dp))

        // Theme section
        Text("Reading Theme", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            ThemeSwatchCard(
                label = "Paper",
                bg = PaperBackground,
                ink = PaperInk,
                selected = preferences.theme == ReadingTheme.PAPER,
                onClick = { onSelectTheme(ReadingTheme.PAPER) },
                modifier = Modifier.weight(1f)
            )
            ThemeSwatchCard(
                label = "Sepia",
                bg = SepiaBackground,
                ink = SepiaInk,
                selected = preferences.theme == ReadingTheme.SEPIA,
                onClick = { onSelectTheme(ReadingTheme.SEPIA) },
                modifier = Modifier.weight(1f)
            )
            ThemeSwatchCard(
                label = "Night",
                bg = NightBackground,
                ink = NightInk,
                selected = preferences.theme == ReadingTheme.NIGHT,
                onClick = { onSelectTheme(ReadingTheme.NIGHT) },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(24.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(modifier = Modifier.height(18.dp))

        // Voice Engine
        Text("Narration Engine", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            VoiceMode.entries.forEach { mode ->
                val modeIcon = when (mode) {
                    VoiceMode.HYBRID_AI -> Icons.Rounded.AutoAwesome
                    VoiceMode.LOCAL_NEURAL -> Icons.Rounded.GraphicEq
                    VoiceMode.OFFLINE_TTS -> Icons.Rounded.SpeakerPhone
                }
                FilterChip(
                    selected = preferences.voiceMode == mode,
                    onClick = { onSelectVoiceMode(mode) },
                    leadingIcon = {
                        Icon(
                            imageVector = modeIcon,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text(mode.label) },
                    modifier = Modifier.testTag("settings_voice_mode_${mode.name.lowercase()}")
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        // Offline Neural Voice Packs Section (Kokoro-82M, Kyutai Pocket TTS, Kitten Nano)
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Offline Neural Voice Engines", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Tap an engine to make it active. Kitten Nano is fastest on mobile CPUs; Kyutai Pocket is most expressive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText
                )
                Spacer(modifier = Modifier.height(10.dp))

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OfflineNeuralEngine.entries.forEach { engine ->
                        val packState = when (engine) {
                            OfflineNeuralEngine.KOKORO -> kokoroModelState
                            OfflineNeuralEngine.POCKET -> pocketModelState
                            OfflineNeuralEngine.KITTEN -> kittenModelState
                        }
                        OfflineVoicePackCard(
                            engine = engine,
                            state = packState,
                            isSelected = preferences.offlineNeuralEngine == engine,
                            onSelect = { onSelectOfflineEngine(engine) },
                            onDownload = { onDownloadEngine(engine) },
                            onCancel = { onCancelEngine(engine) },
                            onDelete = { onDeleteEngine(engine) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                val activeEngine = preferences.offlineNeuralEngine
                val activeReady = when (activeEngine) {
                    OfflineNeuralEngine.KOKORO -> kokoroModelState is KokoroModelState.Ready
                    OfflineNeuralEngine.POCKET -> pocketModelState is KokoroModelState.Ready
                    OfflineNeuralEngine.KITTEN -> kittenModelState is KokoroModelState.Ready
                }
                Text(
                    text = "${activeEngine.displayName} Narrator",
                    style = MaterialTheme.typography.labelMedium,
                    color = extraColors.secondaryText
                )
                if (activeEngine == OfflineNeuralEngine.POCKET) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Uses approved bundled narrator reference clips (no open voice cloning).",
                        style = MaterialTheme.typography.bodySmall,
                        color = extraColors.secondaryText
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    when (activeEngine) {
                        OfflineNeuralEngine.KOKORO -> {
                            KokoroVoicePersona.entries.forEach { persona ->
                                FilterChip(
                                    selected = preferences.kokoroVoice == persona,
                                    onClick = { onSelectKokoroVoice(persona) },
                                    leadingIcon = if (activeReady && preferences.kokoroVoice == persona) {
                                        { Icon(Icons.Rounded.OfflinePin, contentDescription = null, modifier = Modifier.size(15.dp)) }
                                    } else null,
                                    label = { Text("${persona.displayName} · ${persona.descriptor}") },
                                    modifier = Modifier.testTag("settings_kokoro_voice_${persona.name.lowercase()}")
                                )
                            }
                        }
                        OfflineNeuralEngine.POCKET -> {
                            availablePocketVoices.forEach { persona ->
                                FilterChip(
                                    selected = preferences.pocketVoice == persona,
                                    onClick = { onSelectPocketVoice(persona) },
                                    leadingIcon = if (activeReady && preferences.pocketVoice == persona) {
                                        { Icon(Icons.Rounded.OfflinePin, contentDescription = null, modifier = Modifier.size(15.dp)) }
                                    } else null,
                                    label = { Text("${persona.displayName} · ${persona.descriptor}") },
                                    modifier = Modifier.testTag("settings_pocket_voice_${persona.name.lowercase()}")
                                )
                            }
                        }
                        OfflineNeuralEngine.KITTEN -> {
                            KittenVoicePersona.entries.forEach { persona ->
                                FilterChip(
                                    selected = preferences.kittenVoice == persona,
                                    onClick = { onSelectKittenVoice(persona) },
                                    leadingIcon = if (activeReady && preferences.kittenVoice == persona) {
                                        { Icon(Icons.Rounded.OfflinePin, contentDescription = null, modifier = Modifier.size(15.dp)) }
                                    } else null,
                                    label = { Text("${persona.displayName} · ${persona.descriptor}") },
                                    modifier = Modifier.testTag("settings_kitten_voice_${persona.name.lowercase()}")
                                )
                            }
                        }
                    }
                }

                if (activeEngine == OfflineNeuralEngine.POCKET) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "Pocket Speed & Quality",
                        style = MaterialTheme.typography.labelMedium,
                        color = extraColors.secondaryText
                    )
                    if (pocketDiagnostics.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Device profile: $pocketDiagnostics",
                            style = MaterialTheme.typography.bodySmall,
                            color = extraColors.secondaryText
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PocketSpeedProfile.entries.forEach { profile ->
                            FilterChip(
                                selected = preferences.pocketSpeedProfile == profile,
                                onClick = { onSelectPocketSpeedProfile(profile) },
                                label = { Text("${profile.label} · ${profile.badge}") },
                                modifier = Modifier.testTag("settings_pocket_speed_${profile.name.lowercase()}")
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Pre-process next chapters offline", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Automatically prepare the current chapter and next 3 chapters with ${activeEngine.displayName} as you read",
                            style = MaterialTheme.typography.bodySmall,
                            color = extraColors.secondaryText
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Switch(
                        checked = preferences.autoProcessWithKokoroOnImport,
                        onCheckedChange = onToggleAutoProcessKokoro,
                        modifier = Modifier.testTag("settings_auto_process_kokoro_switch")
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Text("Default AI Narrator", style = MaterialTheme.typography.titleSmall)
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            GeminiVoicePersona.entries.forEach { persona ->
                FilterChip(
                    selected = preferences.geminiVoice == persona,
                    onClick = { onSelectGeminiVoice(persona) },
                    label = { Text(persona.displayName) }
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Text("Expressiveness", style = MaterialTheme.typography.titleSmall)
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ExpressivenessLevel.entries.forEach { level ->
                FilterChip(
                    selected = preferences.expressiveness == level,
                    onClick = { onSelectExpressiveness(level) },
                    label = { Text(level.label) },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Text("Narration Tones", style = MaterialTheme.typography.titleSmall)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Disabled tones soften to gentler delivery. At least one stays on. Re-process stored tracks to apply changes.",
            style = MaterialTheme.typography.bodySmall,
            color = extraColors.secondaryText
        )
        Spacer(modifier = Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val enabledCount = NarrationTone.entries.count { it.label in preferences.enabledTones }
            NarrationTone.entries.forEach { tone ->
                val isSelected = tone.label in preferences.enabledTones
                val isLastEnabled = isSelected && enabledCount <= 1
                FilterChip(
                    selected = isSelected,
                    enabled = !isLastEnabled,
                    onClick = { onToggleTone(tone) },
                    label = { Text(tone.label) },
                    modifier = Modifier.testTag("settings_tone_chip_${tone.name.lowercase()}")
                )
            }
        }

        Spacer(modifier = Modifier.height(20.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Prosody Lens by Default", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Display tone pills and emphasized words inline",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText
                )
            }
            Switch(checked = preferences.prosodyLensEnabled, onCheckedChange = onToggleProsodyLens)
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-Scroll While Listening", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Keep the active narrated passage in view",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText
                )
            }
            Switch(checked = preferences.autoScrollEnabled, onCheckedChange = onToggleAutoScroll)
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Fast Single-Pass Live Voice", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Use instant local prosody for live speech (cuts API calls & lag in half)",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText
                )
            }
            Switch(
                checked = preferences.singlePassLiveProsody,
                onCheckedChange = onToggleSinglePassLiveProsody,
                modifier = Modifier.testTag("single_pass_live_switch")
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Allow Android TTS Fallback", style = MaterialTheme.typography.titleSmall)
                Text(
                    "When off, narration pauses instead of switching to the built-in device voice (uses active offline neural voice if downloaded)",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText
                )
            }
            Switch(
                checked = preferences.allowAndroidTtsFallback,
                onCheckedChange = onToggleAllowAndroidFallback,
                modifier = Modifier.testTag("settings_allow_android_fallback_switch")
            )
        }

        Spacer(modifier = Modifier.height(20.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Spacer(modifier = Modifier.height(18.dp))

        // Background Listening Info Card
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = Icons.Rounded.Headphones,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Screen-Off & Cross-App Listening",
                        style = MaterialTheme.typography.titleSmall
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Narration runs in a persistent media playback service with lock-screen controls, headset button support, and automatic pause on calls or headphone disconnects.",
                        style = MaterialTheme.typography.bodySmall,
                        color = extraColors.secondaryText
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Cache management
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Stored & Cached Audio", style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "${formatBytes(cacheSizeBytes)} · Compressed M4A tracks",
                        style = MaterialTheme.typography.bodySmall,
                        color = extraColors.secondaryText
                    )
                }
                OutlinedButton(
                    onClick = onClearCache,
                    enabled = cacheSizeBytes > 0L,
                    modifier = Modifier.testTag("clear_cache_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CleaningServices,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Clear")
                }
            }
        }
    }
}

@Composable
private fun OfflineVoicePackCard(
    engine: OfflineNeuralEngine,
    state: KokoroModelState,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val extraColors = LocalCadenceColors.current
    val key = engine.name.lowercase()
    Surface(
        onClick = onSelect,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("offline_engine_card_$key"),
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        else MaterialTheme.colorScheme.surface,
        border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(engine.displayName, style = MaterialTheme.typography.titleSmall)
                        Surface(
                            shape = RoundedCornerShape(100.dp),
                            color = if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                            else MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Text(
                                text = engine.badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSelected) MaterialTheme.colorScheme.primary else extraColors.secondaryText,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                    val statusText = when (state) {
                        is KokoroModelState.NotDownloaded -> "${engine.summary} · ${engine.sizeLabel}"
                        is KokoroModelState.Downloading -> String.format(
                            Locale.US,
                            "Downloading… %s / %s",
                            formatBytes(state.downloadedBytes),
                            formatBytes(state.totalBytes)
                        )
                        is KokoroModelState.Extracting -> "Extracting (${state.filesExtracted} files)…"
                        is KokoroModelState.Ready -> "Ready offline · ${formatBytes(state.sizeBytes)}"
                        is KokoroModelState.Error -> state.message
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = when (state) {
                            is KokoroModelState.Ready -> MaterialTheme.colorScheme.primary
                            is KokoroModelState.Error -> MaterialTheme.colorScheme.error
                            else -> extraColors.secondaryText
                        }
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                when (state) {
                    is KokoroModelState.NotDownloaded, is KokoroModelState.Error -> {
                        Button(
                            onClick = onDownload,
                            modifier = Modifier.testTag("download_${key}_button")
                        ) {
                            Icon(Icons.Rounded.DownloadForOffline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (state is KokoroModelState.Error) "Retry" else "Get")
                        }
                    }
                    is KokoroModelState.Downloading, is KokoroModelState.Extracting -> {
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.testTag("cancel_${key}_button")
                        ) {
                            Text("Cancel")
                        }
                    }
                    is KokoroModelState.Ready -> {
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier.testTag("delete_${key}_button")
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove ${engine.displayName}", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Remove")
                        }
                    }
                }
            }
            if (state is KokoroModelState.Downloading) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { state.progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(100.dp))
                )
            } else if (state is KokoroModelState.Extracting) {
                Spacer(modifier = Modifier.height(8.dp))
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(100.dp))
                )
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    }
}
