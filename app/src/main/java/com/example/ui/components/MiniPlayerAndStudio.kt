package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.SpeakerPhone
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ai.NarrationTone
import com.example.data.ExpressivenessLevel
import com.example.data.GeminiVoicePersona
import com.example.data.KittenVoicePersona
import com.example.data.KokoroVoicePersona
import com.example.data.OfflineNeuralEngine
import com.example.data.PocketVoicePersona
import com.example.data.ReaderPreferences
import com.example.data.VoiceMode
import com.example.narration.NarrationSnapshot
import com.example.narration.SleepTimerOption
import com.example.narration.VoiceSource
import com.example.ui.theme.LocalCadenceColors
import java.util.Locale

@Composable
fun MiniPlayerBar(
    snapshot: NarrationSnapshot,
    onTogglePlay: () -> Unit,
    onSkipSection: () -> Unit,
    onExpand: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extraColors = LocalCadenceColors.current
    val toneColor = extraColors.colorForEmotion(snapshot.activeEmotion)
    val pulseTransition = rememberInfiniteTransition(label = "buffering_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "pulse_alpha"
    )
    val progress = if (snapshot.totalParagraphsInChapter > 0) {
        ((snapshot.paragraphIndex + 1).toFloat() / snapshot.totalParagraphsInChapter.toFloat())
            .coerceIn(0f, 1f)
    } else 0f

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onExpand)
            .testTag("mini_player_bar"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        shape = RoundedCornerShape(18.dp)
    ) {
        Column {
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.5.dp),
                color = toneColor,
                trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .alpha(if (snapshot.isBuffering) pulseAlpha else 1f)
                        .clip(CircleShape)
                        .background(toneColor)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = snapshot.bookTitle.ifBlank { stringResource(R.string.app_name) },
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = buildString {
                            append(snapshot.activeEmotion)
                            append(" · ")
                            append(
                                if (snapshot.isBuffering) "Preparing…" else snapshot.voiceSource.label
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = extraColors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onTogglePlay,
                    modifier = Modifier.testTag("mini_player_toggle")
                ) {
                    Icon(
                        imageVector = if (snapshot.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (snapshot.isPlaying) R.string.action_pause else R.string.action_play
                        ),
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                IconButton(
                    onClick = onSkipSection,
                    modifier = Modifier.testTag("mini_player_skip_section")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = "Skip to next section",
                        tint = extraColors.secondaryText,
                        modifier = Modifier.size(22.dp)
                    )
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("mini_player_close")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.action_stop),
                        tint = extraColors.secondaryText,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NarrationStudioSheet(
    snapshot: NarrationSnapshot,
    preferences: ReaderPreferences,
    availablePocketVoices: List<PocketVoicePersona>,
    onDismiss: () -> Unit,
    onTogglePlay: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onPrevSection: () -> Unit,
    onNextSection: () -> Unit,
    onRetryAi: () -> Unit,
    onSelectVoiceMode: (VoiceMode) -> Unit,
    onSelectGeminiVoice: (GeminiVoicePersona) -> Unit,
    onSelectOfflineEngine: (OfflineNeuralEngine) -> Unit,
    onSelectKokoroVoice: (KokoroVoicePersona) -> Unit,
    onSelectPocketVoice: (PocketVoicePersona) -> Unit,
    onSelectKittenVoice: (KittenVoicePersona) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectExpressiveness: (ExpressivenessLevel) -> Unit,
    onToggleTone: (NarrationTone) -> Unit,
    onToggleAllowAndroidFallback: (Boolean) -> Unit,
    onSelectSleepTimer: (SleepTimerOption) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val extraColors = LocalCadenceColors.current
    val toneColor = extraColors.colorForEmotion(snapshot.activeEmotion)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = toneColor,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Narration Studio",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Surface(
                    shape = RoundedCornerShape(100.dp),
                    color = toneColor.copy(alpha = 0.16f)
                ) {
                    Text(
                        text = snapshot.activeEmotion,
                        style = MaterialTheme.typography.labelMedium,
                        color = toneColor,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "${snapshot.bookTitle} · ${snapshot.chapterTitle}",
                style = MaterialTheme.typography.bodyMedium,
                color = extraColors.secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (snapshot.activeDeliveryNote.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "“${snapshot.activeDeliveryNote}”",
                    style = MaterialTheme.typography.bodySmall,
                    color = toneColor
                )
            }

            AnimatedVisibility(
                visible = snapshot.voiceSource == VoiceSource.OFFLINE_FALLBACK ||
                    (snapshot.voiceSource == VoiceSource.KOKORO_NEURAL && !snapshot.fallbackMessage.isNullOrBlank())
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = snapshot.fallbackMessage ?: stringResource(R.string.fallback_offline_banner),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRetryAi) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Retry AI")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Transport Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onPrev,
                    modifier = Modifier
                        .size(56.dp)
                        .testTag("studio_prev_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipPrevious,
                        contentDescription = stringResource(R.string.action_previous),
                        modifier = Modifier.size(32.dp)
                    )
                }
                Spacer(modifier = Modifier.width(20.dp))
                FilledIconButton(
                    onClick = onTogglePlay,
                    modifier = Modifier
                        .size(68.dp)
                        .testTag("studio_play_pause_button"),
                    shape = CircleShape,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Icon(
                        imageVector = if (snapshot.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = stringResource(
                            if (snapshot.isPlaying) R.string.action_pause else R.string.action_play
                        ),
                        modifier = Modifier.size(34.dp)
                    )
                }
                Spacer(modifier = Modifier.width(20.dp))
                IconButton(
                    onClick = onNext,
                    modifier = Modifier
                        .size(56.dp)
                        .testTag("studio_next_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = stringResource(R.string.action_next),
                        modifier = Modifier.size(32.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (snapshot.isCurrentChapterStored) {
                    Icon(
                        imageVector = Icons.Rounded.OfflinePin,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Stored track · ",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = "Paragraph ${snapshot.paragraphIndex + 1} of ${snapshot.totalParagraphsInChapter.coerceAtLeast(1)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText
                )
            }

            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally)
            ) {
                TextButton(
                    onClick = onPrevSection,
                    modifier = Modifier.testTag("studio_prev_section_button")
                ) {
                    Icon(Icons.Rounded.FastRewind, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Prev Section")
                }
                TextButton(
                    onClick = onNextSection,
                    modifier = Modifier.testTag("studio_next_section_button")
                ) {
                    Text("Skip Section")
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(Icons.Rounded.FastForward, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(modifier = Modifier.height(16.dp))

            // Voice Engine Mode
            Text(
                text = "Voice Engine",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(10.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                VoiceMode.entries.forEach { mode ->
                    val selected = preferences.voiceMode == mode
                    val icon = when (mode) {
                        VoiceMode.HYBRID_AI -> Icons.Rounded.AutoAwesome
                        VoiceMode.LOCAL_NEURAL -> Icons.Rounded.GraphicEq
                        VoiceMode.OFFLINE_TTS -> Icons.Rounded.SpeakerPhone
                    }
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectVoiceMode(mode) },
                        leadingIcon = {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = { Text(mode.label) },
                        modifier = Modifier.testTag("voice_mode_${mode.name.lowercase()}")
                    )
                }
            }

            // Gemini Persona Selector
            AnimatedVisibility(visible = preferences.voiceMode == VoiceMode.HYBRID_AI) {
                Column(modifier = Modifier.padding(top = 18.dp)) {
                    Text(
                        text = "AI Narrator Persona",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        GeminiVoicePersona.entries.forEach { persona ->
                            val selected = preferences.geminiVoice == persona
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectGeminiVoice(persona) },
                                label = { Text("${persona.displayName} · ${persona.descriptor.substringBefore(' ')}") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
                    }
                }
            }

            // Offline Neural Engine & Narrator Selector
            AnimatedVisibility(visible = preferences.voiceMode == VoiceMode.LOCAL_NEURAL) {
                Column(modifier = Modifier.padding(top = 16.dp)) {
                    Text(
                        text = "Offline Neural Engine",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OfflineNeuralEngine.entries.forEach { engine ->
                            FilterChip(
                                selected = preferences.offlineNeuralEngine == engine,
                                onClick = { onSelectOfflineEngine(engine) },
                                label = { Text("${engine.displayName} · ${engine.badge}") },
                                modifier = Modifier.testTag("studio_offline_engine_${engine.name.lowercase()}")
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "${preferences.offlineNeuralEngine.displayName} Narrator",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        when (preferences.offlineNeuralEngine) {
                            OfflineNeuralEngine.KOKORO -> {
                                KokoroVoicePersona.entries.forEach { persona ->
                                    FilterChip(
                                        selected = preferences.kokoroVoice == persona,
                                        onClick = { onSelectKokoroVoice(persona) },
                                        label = { Text("${persona.displayName} · ${persona.descriptor}") }
                                    )
                                }
                            }
                            OfflineNeuralEngine.POCKET -> {
                                availablePocketVoices.forEach { persona ->
                                    FilterChip(
                                        selected = preferences.pocketVoice == persona,
                                        onClick = { onSelectPocketVoice(persona) },
                                        label = { Text("${persona.displayName} · ${persona.descriptor}") }
                                    )
                                }
                            }
                            OfflineNeuralEngine.KITTEN -> {
                                KittenVoicePersona.entries.forEach { persona ->
                                    FilterChip(
                                        selected = preferences.kittenVoice == persona,
                                        onClick = { onSelectKittenVoice(persona) },
                                        label = { Text("${persona.displayName} · ${persona.descriptor}") }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Allow Android TTS Fallback",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Off pauses instead of switching to built-in device speech",
                        style = MaterialTheme.typography.bodySmall,
                        color = extraColors.secondaryText
                    )
                }
                androidx.compose.material3.Switch(
                    checked = preferences.allowAndroidTtsFallback,
                    onCheckedChange = onToggleAllowAndroidFallback,
                    modifier = Modifier.testTag("studio_allow_android_fallback_switch")
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Speed Slider
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Reading Speed",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = String.format(Locale.US, "%.2f×", preferences.speedMultiplier),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Slider(
                value = preferences.speedMultiplier,
                onValueChange = onSelectSpeed,
                valueRange = 0.75f..2.0f,
                steps = 24,
                modifier = Modifier.testTag("speed_slider")
            )

            Spacer(modifier = Modifier.height(10.dp))

            // Expressiveness
            Text(
                text = "Emotional Expressiveness",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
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

            // Toggleable Narration Tones
            Text(
                text = "Narration Tones",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Turn off any tone you want softened immediately during listening.",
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
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = extraColors.colorForEmotion(tone.label).copy(alpha = 0.2f),
                            selectedLabelColor = MaterialTheme.colorScheme.onSurface
                        ),
                        modifier = Modifier.testTag("studio_tone_chip_${tone.name.lowercase()}")
                    )
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Sleep Timer
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Rounded.Bedtime,
                    contentDescription = null,
                    tint = extraColors.secondaryText,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "Sleep Timer",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.weight(1f))
                snapshot.sleepTimerRemainingMs?.let { rem ->
                    val mins = (rem / 60000L)
                    val secs = (rem % 60000L) / 1000L
                    Text(
                        text = String.format(Locale.US, "%d:%02d left", mins, secs),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SleepTimerOption.entries.forEach { option ->
                    FilterChip(
                        selected = snapshot.sleepTimerOption == option,
                        onClick = { onSelectSleepTimer(option) },
                        label = { Text(option.label) }
                    )
                }
            }
        }
    }
}
