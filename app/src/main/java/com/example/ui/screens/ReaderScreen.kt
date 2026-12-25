package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadForOffline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.OfflinePin
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.data.ChapterAudioTrackEntity
import com.example.data.ChapterEntity
import com.example.data.ProsodySegmentEntity
import com.example.data.ReaderPreferences
import com.example.data.VoiceMode
import com.example.narration.BookProcessingState
import com.example.narration.NarrationSnapshot
import com.example.narration.VoiceSource
import com.example.parsers.SectionType
import com.example.ui.ReaderViewModel
import com.example.ui.theme.LiterataFontFamily
import com.example.ui.theme.LocalCadenceColors
import org.json.JSONArray
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReaderScreen(
    bookId: Long,
    initialParagraphIndex: Int,
    viewModel: ReaderViewModel,
    preferences: ReaderPreferences,
    narration: NarrationSnapshot,
    kokoroReady: Boolean,
    onBack: () -> Unit,
    onOpenTypography: () -> Unit,
    onToggleProsodyLens: (Boolean) -> Unit,
    onPlayFromHere: (chapterIndex: Int, paragraphIndex: Int) -> Unit,
    onRetryAi: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val book by viewModel.book.collectAsStateWithLifecycle()
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val chapterTracks by viewModel.chapterTracks.collectAsStateWithLifecycle()
    val processingState by viewModel.processingState.collectAsStateWithLifecycle()
    val currentChapterIdx by viewModel.currentChapterIndex.collectAsStateWithLifecycle()
    val prosodyMap by viewModel.chapterProsody.collectAsStateWithLifecycle()
    val analyzingParagraph by viewModel.analyzingParagraph.collectAsStateWithLifecycle()
    val inspectedError by viewModel.inspectedError.collectAsStateWithLifecycle()

    val extraColors = LocalCadenceColors.current
    val listState = rememberLazyListState()

    var showChaptersSheet by remember { mutableStateOf(false) }
    var selectedParagraph by remember { mutableStateOf<Pair<Int, String>?>(null) }
    var didInitialScroll by remember { mutableStateOf(false) }

    val chapter = chapters.getOrNull(currentChapterIdx)
    val paragraphs = remember(chapter) { chapter?.paragraphs() ?: emptyList() }
    val isNarratingThisBook = narration.bookId == bookId && narration.isVisible

    // Keep chapter synced when background narration crosses a chapter boundary
    LaunchedEffect(narration.chapterIndex, isNarratingThisBook) {
        if (isNarratingThisBook && narration.chapterIndex != currentChapterIdx) {
            viewModel.syncChapterFromNarration(narration.chapterIndex)
        }
    }

    // Initial jump to bookmark or saved position
    LaunchedEffect(paragraphs.size) {
        if (!didInitialScroll && paragraphs.isNotEmpty()) {
            val target = initialParagraphIndex.coerceIn(0, paragraphs.lastIndex)
            if (target > 0) {
                listState.scrollToItem(target)
            }
            didInitialScroll = true
        }
    }

    // Auto-scroll gently as narration advances
    LaunchedEffect(narration.paragraphIndex, narration.chapterIndex, isNarratingThisBook, preferences.autoScrollEnabled) {
        if (isNarratingThisBook &&
            narration.isPlaying &&
            preferences.autoScrollEnabled &&
            narration.chapterIndex == currentChapterIdx &&
            narration.paragraphIndex in paragraphs.indices
        ) {
            listState.animateScrollToItem(narration.paragraphIndex)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Minimal Literary Reader Top Bar
        Surface(
            color = MaterialTheme.colorScheme.background,
            tonalElevation = 1.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onBack,
                    modifier = Modifier.testTag("reader_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.cd_back)
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { showChaptersSheet = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                ) {
                    Text(
                        text = book?.title ?: "Reading",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = chapter?.title ?: "",
                        style = MaterialTheme.typography.bodySmall,
                        color = extraColors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                IconButton(
                    onClick = { onToggleProsodyLens(!preferences.prosodyLensEnabled) },
                    modifier = Modifier.testTag("reader_prosody_toggle")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = stringResource(R.string.cd_prosody_lens),
                        tint = if (preferences.prosodyLensEnabled) MaterialTheme.colorScheme.primary
                        else extraColors.secondaryText
                    )
                }
                IconButton(
                    onClick = onOpenTypography,
                    modifier = Modifier.testTag("reader_typography_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.TextFields,
                        contentDescription = stringResource(R.string.cd_theme_settings)
                    )
                }
                IconButton(
                    onClick = { showChaptersSheet = true },
                    modifier = Modifier.testTag("reader_chapters_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.List,
                        contentDescription = stringResource(R.string.cd_chapters)
                    )
                }
            }
        }

        // Skipped section banner (ToC / Copyright / etc.)
        AnimatedVisibility(visible = chapter?.isSkipped == true) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SkipNext,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Skipped in narration (${runCatching { SectionType.valueOf(chapter?.sectionType ?: "CONTENT").label }.getOrDefault("Section")})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    val nextStoryIdx = chapters.indexOfFirst { it.chapterIndex > currentChapterIdx && !it.isSkipped }
                    if (nextStoryIdx >= 0) {
                        TextButton(onClick = { viewModel.selectChapter(nextStoryIdx) }) {
                            Text("Jump ahead")
                        }
                    }
                }
            }
        }

        // Offline fallback notice banner
        AnimatedVisibility(visible = isNarratingThisBook && narration.voiceSource == VoiceSource.OFFLINE_FALLBACK) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = narration.fallbackMessage ?: stringResource(R.string.fallback_offline_banner),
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
                        Text("Retry")
                    }
                }
            }
        }

        // Centered Reading Column (adaptive measure for tablets/foldables)
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    start = preferences.horizontalMarginDp.dp,
                    end = preferences.horizontalMarginDp.dp,
                    top = 20.dp,
                    bottom = 120.dp
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxSize()
            ) {
                item(key = "chapter_header") {
                    Column(modifier = Modifier.padding(bottom = 12.dp)) {
                        Text(
                            text = "Chapter ${currentChapterIdx + 1} of ${chapters.size.coerceAtLeast(1)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = chapter?.title ?: "",
                            style = MaterialTheme.typography.displaySmall,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.width(72.dp)
                        )
                    }
                }

                itemsIndexed(
                    items = paragraphs,
                    key = { idx, _ -> "${currentChapterIdx}_$idx" }
                ) { idx, text ->
                    val isActive = isNarratingThisBook &&
                        narration.chapterIndex == currentChapterIdx &&
                        narration.paragraphIndex == idx
                    val prosody = prosodyMap[idx]
                    val toneColor = prosody?.let { extraColors.colorForEmotion(it.emotion) }
                        ?: MaterialTheme.colorScheme.primary
                    val bgColor by animateColorAsState(
                        targetValue = if (isActive) extraColors.activeHighlight
                        else Color.Transparent,
                        label = "active_para_bg"
                    )

                    val weightedPhrases = remember(prosody?.weightedPhrasesJson) {
                        parseWeightedPhrases(prosody?.weightedPhrasesJson)
                    }
                    val renderedText = remember(text, weightedPhrases, preferences.prosodyLensEnabled, toneColor) {
                        if (preferences.prosodyLensEnabled && weightedPhrases.isNotEmpty()) {
                            highlightWeightedPhrases(text, weightedPhrases, toneColor)
                        } else {
                            AnnotatedString(text)
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(bgColor)
                            .clickable { selectedParagraph = idx to text }
                            .padding(
                                horizontal = if (isActive) 12.dp else 4.dp,
                                vertical = if (isActive) 10.dp else 4.dp
                            )
                            .testTag("paragraph_$idx")
                    ) {
                        if (preferences.prosodyLensEnabled && prosody != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(bottom = 5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(toneColor)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "${prosody.emotion} · ${if (prosody.source == "AI") "AI" else "Local"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = toneColor
                                )
                                if (isActive) {
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "• Reading aloud",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        Text(
                            text = renderedText,
                            fontFamily = LiterataFontFamily,
                            fontSize = preferences.fontSizeSp.sp,
                            lineHeight = (preferences.fontSizeSp * preferences.lineHeightMultiplier).sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                    }
                }

                // Chapter navigation footer
                item(key = "chapter_footer") {
                    Spacer(modifier = Modifier.height(12.dp))
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.selectChapter(currentChapterIdx - 1) },
                            enabled = currentChapterIdx > 0
                        ) {
                            Icon(Icons.Rounded.ChevronLeft, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("Previous")
                        }
                        Button(
                            onClick = { viewModel.selectChapter(currentChapterIdx + 1) },
                            enabled = currentChapterIdx < chapters.lastIndex
                        ) {
                            Text("Next Chapter")
                            Icon(Icons.Rounded.ChevronRight, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }

    // Passage Action & Prosody Inspector Sheet
    selectedParagraph?.let { (paraIdx, paraText) ->
        val prosody = prosodyMap[paraIdx]
        val isAnalyzing = analyzingParagraph == paraIdx
        PassageInspectorSheet(
            chapterTitle = chapter?.title ?: "",
            paragraphIndex = paraIdx,
            paragraphText = paraText,
            prosody = prosody,
            isAnalyzing = isAnalyzing,
            errorMessage = inspectedError,
            onDismiss = {
                selectedParagraph = null
                viewModel.clearInspectedError()
            },
            onPlayFromHere = {
                selectedParagraph = null
                onPlayFromHere(currentChapterIdx, paraIdx)
            },
            onBookmark = {
                viewModel.saveBookmark(
                    chapterIndex = currentChapterIdx,
                    chapterTitle = chapter?.title ?: "Chapter ${currentChapterIdx + 1}",
                    paragraphIndex = paraIdx,
                    text = paraText,
                    emotion = prosody?.emotion ?: "Reflective"
                )
                selectedParagraph = null
            },
            onAnalyzeAi = {
                viewModel.analyzeParagraphWithAi(
                    currentChapterIdx,
                    paraIdx,
                    paraText,
                    enabledTones = preferences.enabledTones
                )
            }
        )
    }

    // Chapters & Offline Audio Sheet
    if (showChaptersSheet) {
        val useKokoroPrimary = preferences.voiceMode == VoiceMode.LOCAL_NEURAL
        ChaptersSheet(
            chapters = chapters,
            chapterTracks = chapterTracks,
            processingState = processingState,
            currentChapterIndex = currentChapterIdx,
            useKokoroPrimary = useKokoroPrimary,
            kokoroReady = kokoroReady,
            kokoroVoiceLabel = preferences.activeOfflineVoiceDisplayName(),
            onDismiss = { showChaptersSheet = false },
            onSelectChapter = { idx ->
                viewModel.selectChapter(idx)
                showChaptersSheet = false
            },
            onToggleSkip = { ch -> viewModel.toggleChapterSkipped(ch) },
            onAutoSkipFrontMatter = { viewModel.autoSkipFrontMatter() },
            onProcessAll = {
                if (useKokoroPrimary) {
                    viewModel.processBookWithKokoro(
                        context = context,
                        kokoroVoice = preferences.kokoroVoice,
                        expressiveness = preferences.expressiveness,
                        baseSpeed = preferences.speedMultiplier,
                        enabledTones = preferences.enabledTones,
                        offlineEngine = preferences.offlineNeuralEngine,
                        pocketVoice = preferences.pocketVoice,
                        kittenVoice = preferences.kittenVoice
                    )
                } else {
                    viewModel.processBookAudio(
                        context = context,
                        voicePersona = preferences.geminiVoice,
                        expressiveness = preferences.expressiveness,
                        enabledTones = preferences.enabledTones,
                        metadataOnly = false
                    )
                }
            },
            onProcessAllWithKokoro = {
                viewModel.processBookWithKokoro(
                    context = context,
                    kokoroVoice = preferences.kokoroVoice,
                    expressiveness = preferences.expressiveness,
                    baseSpeed = preferences.speedMultiplier,
                    enabledTones = preferences.enabledTones,
                    offlineEngine = preferences.offlineNeuralEngine,
                    pocketVoice = preferences.pocketVoice,
                    kittenVoice = preferences.kittenVoice
                )
            },
            onPrepareMetadata = {
                viewModel.processBookAudio(
                    context = context,
                    voicePersona = preferences.geminiVoice,
                    expressiveness = preferences.expressiveness,
                    enabledTones = preferences.enabledTones,
                    metadataOnly = true
                )
            },
            onProcessChapter = { idx ->
                if (useKokoroPrimary) {
                    viewModel.processBookWithKokoro(
                        context = context,
                        kokoroVoice = preferences.kokoroVoice,
                        expressiveness = preferences.expressiveness,
                        baseSpeed = preferences.speedMultiplier,
                        onlyChapterIndex = idx,
                        enabledTones = preferences.enabledTones,
                        offlineEngine = preferences.offlineNeuralEngine,
                        pocketVoice = preferences.pocketVoice,
                        kittenVoice = preferences.kittenVoice
                    )
                } else {
                    viewModel.processBookAudio(
                        context = context,
                        voicePersona = preferences.geminiVoice,
                        expressiveness = preferences.expressiveness,
                        enabledTones = preferences.enabledTones,
                        onlyChapterIndex = idx,
                        metadataOnly = false
                    )
                }
            },
            onPauseProcessing = { viewModel.pauseBookProcessing() },
            onDismissProcessing = { viewModel.dismissProcessingBanner() },
            onDeleteTrack = { idx -> viewModel.deleteStoredChapterTrack(idx) }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PassageInspectorSheet(
    chapterTitle: String,
    paragraphIndex: Int,
    paragraphText: String,
    prosody: ProsodySegmentEntity?,
    isAnalyzing: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onPlayFromHere: () -> Unit,
    onBookmark: () -> Unit,
    onAnalyzeAi: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val extraColors = LocalCadenceColors.current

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
                text = "Passage · Paragraph ${paragraphIndex + 1}",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "“${paragraphText.take(150)}${if (paragraphText.length > 150) "…" else ""}”",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onPlayFromHere,
                    modifier = Modifier.weight(1f).testTag("passage_play_from_here")
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Listen Here")
                }
                OutlinedButton(
                    onClick = onBookmark,
                    modifier = Modifier.weight(1f).testTag("passage_bookmark")
                ) {
                    Icon(Icons.Rounded.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Bookmark")
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Prosody & Tone Breakdown", style = MaterialTheme.typography.titleSmall)
                TextButton(
                    onClick = onAnalyzeAi,
                    enabled = !isAnalyzing,
                    modifier = Modifier.testTag("analyze_prosody_ai_button")
                ) {
                    if (isAnalyzing) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(if (isAnalyzing) "Analyzing…" else "Analyze with AI")
                }
            }

            errorMessage?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            if (prosody != null) {
                val toneColor = extraColors.colorForEmotion(prosody.emotion)
                val weighted = remember(prosody.weightedPhrasesJson) {
                    parseWeightedPhrases(prosody.weightedPhrasesJson)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(100.dp),
                        color = toneColor.copy(alpha = 0.16f)
                    ) {
                        Text(
                            text = "${prosody.emotion} · ${prosody.source}",
                            style = MaterialTheme.typography.labelMedium,
                            color = toneColor,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        text = String.format(
                            Locale.US,
                            "Rate %.2f× · Pitch %+.2f · Pause %dms",
                            prosody.rateMultiplier,
                            prosody.pitchOffset,
                            prosody.pauseAfterMs
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = extraColors.secondaryText
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Intensity",
                    style = MaterialTheme.typography.labelSmall,
                    color = extraColors.secondaryText
                )
                Spacer(modifier = Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { prosody.intensity.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(100.dp)),
                    color = toneColor,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                )

                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Direction: ${prosody.deliveryNote}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )

                if (weighted.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "Weighted Emphasis",
                        style = MaterialTheme.typography.labelSmall,
                        color = extraColors.secondaryText
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        weighted.forEach { phrase ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = toneColor.copy(alpha = 0.14f)
                            ) {
                                Text(
                                    text = phrase,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = toneColor,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = "Tap “Analyze with AI” or press “Listen Here” to compute dynamic prosody, semantic weight, and emotional tone for this passage in $chapterTitle.",
                    style = MaterialTheme.typography.bodySmall,
                    color = extraColors.secondaryText,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChaptersSheet(
    chapters: List<ChapterEntity>,
    chapterTracks: Map<Int, ChapterAudioTrackEntity>,
    processingState: BookProcessingState?,
    currentChapterIndex: Int,
    useKokoroPrimary: Boolean,
    kokoroReady: Boolean,
    kokoroVoiceLabel: String,
    onDismiss: () -> Unit,
    onSelectChapter: (Int) -> Unit,
    onToggleSkip: (ChapterEntity) -> Unit,
    onAutoSkipFrontMatter: () -> Unit,
    onProcessAll: () -> Unit,
    onProcessAllWithKokoro: () -> Unit,
    onPrepareMetadata: () -> Unit,
    onProcessChapter: (Int) -> Unit,
    onPauseProcessing: () -> Unit,
    onDismissProcessing: () -> Unit,
    onDeleteTrack: (Int) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val extraColors = LocalCadenceColors.current
    val narrativeChapters = chapters.filter { !it.isSkipped }
    val storedNarrativeCount = narrativeChapters.count { chapterTracks.containsKey(it.chapterIndex) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Chapters & Audio",
                    style = MaterialTheme.typography.headlineSmall
                )
                TextButton(
                    onClick = onAutoSkipFrontMatter,
                    modifier = Modifier.testTag("auto_skip_front_matter")
                ) {
                    Text("Auto-skip ToC")
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // Process & Store Entire Book Audio Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Stored Audiobook Tracks",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                text = "$storedNarrativeCount of ${narrativeChapters.size} active chapters stored offline",
                                style = MaterialTheme.typography.bodySmall,
                                color = extraColors.secondaryText
                            )
                        }
                        if (processingState?.isRunning == true) {
                            OutlinedButton(
                                onClick = onPauseProcessing,
                                modifier = Modifier.testTag("pause_book_processing")
                            ) {
                                Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Pause")
                            }
                        } else {
                            Button(
                                onClick = onProcessAll,
                                enabled = narrativeChapters.isNotEmpty(),
                                modifier = Modifier.testTag("process_book_audio_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DownloadForOffline,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    when {
                                        storedNarrativeCount >= narrativeChapters.size -> "Ready"
                                        useKokoroPrimary -> "Build ($kokoroVoiceLabel)"
                                        else -> "Process Book"
                                    }
                                )
                            }
                        }
                    }

                    if (processingState?.isRunning != true && narrativeChapters.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (!useKokoroPrimary && kokoroReady) {
                                    "Pre-build offline ($kokoroVoiceLabel) or save tone directions only"
                                } else {
                                    "Lightweight: save chapter tone & script directions without audio"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = extraColors.secondaryText,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            if (!useKokoroPrimary && kokoroReady) {
                                TextButton(
                                    onClick = onProcessAllWithKokoro,
                                    modifier = Modifier.testTag("process_kokoro_book_button")
                                ) {
                                    Text("Offline")
                                }
                            }
                            TextButton(
                                onClick = onPrepareMetadata,
                                modifier = Modifier.testTag("prepare_tone_plan_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Tone Plan")
                            }
                        }
                    }

                    if (processingState != null) {
                        Spacer(modifier = Modifier.height(10.dp))
                        if (processingState.isRunning) {
                            LinearProgressIndicator(
                                progress = { processingState.progressFraction },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(5.dp)
                                    .clip(RoundedCornerShape(100.dp)),
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = processingState.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = extraColors.secondaryText
                            )
                        } else if (processingState.errorMessage != null) {
                            Text(
                                text = processingState.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            TextButton(onClick = onDismissProcessing) { Text("Dismiss") }
                        } else if (processingState.statusMessage.isNotBlank()) {
                            Text(
                                text = processingState.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Toggle “Skip” on Table of Contents, Copyright, or Index pages to bypass them during playback and audio generation.",
                style = MaterialTheme.typography.bodySmall,
                color = extraColors.secondaryText,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                itemsIndexed(chapters, key = { _, ch -> ch.id }) { idx, ch ->
                    val selected = idx == currentChapterIndex
                    val track = chapterTracks[ch.chapterIndex]
                    val sectionLabel = runCatching { SectionType.valueOf(ch.sectionType).label }.getOrDefault("Chapter")
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                        else MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = if (ch.isSkipped) 0.45f else 0.9f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectChapter(idx) }
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "${idx + 1}.",
                                style = MaterialTheme.typography.labelLarge,
                                color = if (selected) MaterialTheme.colorScheme.primary else extraColors.secondaryText,
                                modifier = Modifier.width(26.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = ch.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (ch.isSkipped) extraColors.secondaryText
                                    else MaterialTheme.colorScheme.onSurface,
                                    textDecoration = if (ch.isSkipped) TextDecoration.LineThrough else TextDecoration.None,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (ch.sectionType != SectionType.CONTENT.name) {
                                        Text(
                                            text = sectionLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = extraColors.secondaryText
                                        )
                                    }
                                    if (track != null) {
                                        val mins = (track.durationMs / 60000L)
                                        val secs = (track.durationMs % 60000L) / 1000L
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                imageVector = Icons.Rounded.OfflinePin,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(12.dp)
                                            )
                                            Spacer(modifier = Modifier.width(2.dp))
                                            Text(
                                                text = String.format(Locale.US, "%d:%02d stored", mins, secs),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                        }
                                    }
                                }
                            }

                            if (track != null) {
                                IconButton(onClick = { onDeleteTrack(ch.chapterIndex) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = "Delete stored chapter audio",
                                        tint = extraColors.secondaryText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            } else if (!ch.isSkipped && processingState?.isRunning != true) {
                                IconButton(onClick = { onProcessChapter(ch.chapterIndex) }) {
                                    Icon(
                                        imageVector = Icons.Rounded.DownloadForOffline,
                                        contentDescription = "Store audio for ${ch.title}",
                                        tint = extraColors.secondaryText,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }

                            Switch(
                                checked = !ch.isSkipped,
                                onCheckedChange = { onToggleSkip(ch) },
                                modifier = Modifier.testTag("toggle_chapter_include_${ch.chapterIndex}")
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun parseWeightedPhrases(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
    }.getOrDefault(emptyList())
}

private fun highlightWeightedPhrases(
    text: String,
    phrases: List<String>,
    accentColor: Color
): AnnotatedString {
    return buildAnnotatedString {
        append(text)
        for (phrase in phrases) {
            if (phrase.length < 3) continue
            val regex = Regex(Regex.escape(phrase), RegexOption.IGNORE_CASE)
            regex.findAll(text).forEach { match ->
                addStyle(
                    style = SpanStyle(
                        fontWeight = FontWeight.SemiBold,
                        color = accentColor,
                        textDecoration = TextDecoration.Underline
                    ),
                    start = match.range.first,
                    end = match.range.last + 1
                )
            }
        }
    }
}
