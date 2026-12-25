package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.data.ReaderPreferences
import com.example.ui.theme.NightBackground
import com.example.ui.theme.NightInk
import com.example.ui.theme.PaperBackground
import com.example.ui.theme.PaperInk
import com.example.ui.theme.ReadingTheme
import com.example.ui.theme.SepiaBackground
import com.example.ui.theme.SepiaInk
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TypographyThemeSheet(
    preferences: ReaderPreferences,
    onDismiss: () -> Unit,
    onSelectTheme: (ReadingTheme) -> Unit,
    onFontSizeChange: (Float) -> Unit,
    onLineHeightChange: (Float) -> Unit,
    onMarginChange: (Float) -> Unit,
    onToggleProsodyLens: (Boolean) -> Unit,
    onToggleAutoScroll: (Boolean) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = "Appearance & Typography",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(16.dp))

            // Theme Swatches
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
                    modifier = Modifier.weight(1f).testTag("theme_paper")
                )
                ThemeSwatchCard(
                    label = "Sepia",
                    bg = SepiaBackground,
                    ink = SepiaInk,
                    selected = preferences.theme == ReadingTheme.SEPIA,
                    onClick = { onSelectTheme(ReadingTheme.SEPIA) },
                    modifier = Modifier.weight(1f).testTag("theme_sepia")
                )
                ThemeSwatchCard(
                    label = "Night",
                    bg = NightBackground,
                    ink = NightInk,
                    selected = preferences.theme == ReadingTheme.NIGHT,
                    onClick = { onSelectTheme(ReadingTheme.NIGHT) },
                    modifier = Modifier.weight(1f).testTag("theme_night")
                )
            }

            Spacer(modifier = Modifier.height(22.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(modifier = Modifier.height(14.dp))

            LabeledSlider(
                label = "Text Size",
                valueLabel = "${preferences.fontSizeSp.toInt()} sp",
                value = preferences.fontSizeSp,
                range = 14f..26f,
                onValueChange = onFontSizeChange
            )
            LabeledSlider(
                label = "Line Spacing",
                valueLabel = String.format(Locale.US, "%.2f×", preferences.lineHeightMultiplier),
                value = preferences.lineHeightMultiplier,
                range = 1.35f..2.05f,
                onValueChange = onLineHeightChange
            )
            LabeledSlider(
                label = "Page Margins",
                valueLabel = "${preferences.horizontalMarginDp.toInt()} dp",
                value = preferences.horizontalMarginDp,
                range = 12f..36f,
                onValueChange = onMarginChange
            )

            Spacer(modifier = Modifier.height(10.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Prosody Lens", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Show emotional tone tags and emphasized key phrases",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = preferences.prosodyLensEnabled,
                    onCheckedChange = onToggleProsodyLens,
                    modifier = Modifier.testTag("switch_prosody_lens")
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Auto-Scroll", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Follow the narrated paragraph smoothly",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = preferences.autoScrollEnabled,
                    onCheckedChange = onToggleAutoScroll
                )
            }
        }
    }
}

@Composable
fun ThemeSwatchCard(
    label: String,
    bg: Color,
    ink: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                shape = RoundedCornerShape(14.dp)
            )
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Aa",
            style = MaterialTheme.typography.headlineSmall,
            color = ink
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (selected) {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = ink
            )
        }
    }
}

@Composable
private fun LabeledSlider(
    label: String,
    valueLabel: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = label, style = MaterialTheme.typography.titleSmall)
            Text(
                text = valueLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range
        )
    }
}
