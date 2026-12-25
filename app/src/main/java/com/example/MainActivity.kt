package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.material.icons.rounded.LibraryBooks
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.ai.KittenModelManager
import com.example.ai.KokoroModelManager
import com.example.ai.KokoroModelState
import com.example.ai.KokoroTtsEngine
import com.example.ai.OfflineModelRegistry
import com.example.ai.PocketModelManager
import com.example.ai.configureAppCheck
import com.example.data.OfflineNeuralEngine
import com.example.narration.BookAudioProcessor
import com.example.narration.KokoroBookProcessor
import com.example.narration.KokoroChapterWindowPlanner
import com.example.narration.NarrationController
import com.example.narration.ProcessingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.example.ui.MainViewModel
import com.example.ui.ReaderViewModel
import com.example.ui.components.MiniPlayerBar
import com.example.ui.components.NarrationStudioSheet
import com.example.ui.components.TypographyThemeSheet
import com.example.ui.screens.BookmarksScreen
import com.example.ui.screens.LibraryScreen
import com.example.ui.screens.ReaderScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.CadenceTheme
import com.example.ui.theme.ReadingTheme

private const val ROUTE_LIBRARY = "library"
private const val ROUTE_BOOKMARKS = "bookmarks"
private const val ROUTE_SETTINGS = "settings"
private const val ROUTE_READER = "reader/{bookId}/{chapterIdx}/{paraIdx}"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure Firebase App Check with launch intent before any UI or ViewModels.
        configureAppCheck(this, intent)

        // STEP 2: Enable edge-to-edge display and mount Compose hierarchy.
        enableEdgeToEdge()

        val app = application as CadenceApplication
        setContent {
            val mainViewModel: MainViewModel = viewModel(
                factory = MainViewModel.Factory(app.libraryRepository, app.preferencesRepository)
            )
            val preferences by mainViewModel.preferences.collectAsStateWithLifecycle()

            CadenceTheme(readingTheme = preferences.theme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CadenceAppRoot(
                        mainViewModel = mainViewModel,
                        app = app,
                        launchIntent = intent
                    )
                }
            }
        }
    }
}

@Composable
private fun CadenceAppRoot(
    mainViewModel: MainViewModel,
    app: CadenceApplication,
    launchIntent: Intent?
) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: ROUTE_LIBRARY

    val books by mainViewModel.books.collectAsStateWithLifecycle()
    val storedTrackCounts by mainViewModel.storedTrackCounts.collectAsStateWithLifecycle()
    val bookmarks by mainViewModel.bookmarks.collectAsStateWithLifecycle()
    val preferences by mainViewModel.preferences.collectAsStateWithLifecycle()
    val importState by mainViewModel.importState.collectAsStateWithLifecycle()
    val cacheSizeBytes by mainViewModel.cacheSizeBytes.collectAsStateWithLifecycle()
    val processingStates by mainViewModel.processingStates.collectAsStateWithLifecycle()
    val narration by NarrationController.state.collectAsStateWithLifecycle()
    val kokoroModelState by KokoroModelManager.state.collectAsStateWithLifecycle()
    val pocketModelState by PocketModelManager.state.collectAsStateWithLifecycle()
    val kittenModelState by KittenModelManager.state.collectAsStateWithLifecycle()
    val availablePocketVoices = remember(pocketModelState) {
        PocketModelManager.availableVoices(context)
    }
    val activeOfflineReady = when (preferences.offlineNeuralEngine) {
        OfflineNeuralEngine.KOKORO -> kokoroModelState is KokoroModelState.Ready
        OfflineNeuralEngine.POCKET -> pocketModelState is KokoroModelState.Ready
        OfflineNeuralEngine.KITTEN -> kittenModelState is KokoroModelState.Ready
    }
    val uiScope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(Unit) {
        OfflineModelRegistry.refreshAll(context)
    }

    var showStudioSheet by remember { mutableStateOf(false) }
    var showTypographySheet by remember { mutableStateOf(false) }
    var pendingPlayback by remember { mutableStateOf<Triple<Long, Int, Int>?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Whether granted or denied, proceed to start foreground audio narration seamlessly
        pendingPlayback?.let { (bId, chIdx, pIdx) ->
            NarrationController.startPlayback(context, bId, chIdx, pIdx)
            pendingPlayback = null
        }
    }

    fun requestAndStartNarration(bookId: Long, chapterIdx: Int, paraIdx: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingPlayback = Triple(bookId, chapterIdx, paraIdx)
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        NarrationController.startPlayback(context, bookId, chapterIdx, paraIdx)
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            mainViewModel.importBook(uri) { importedBook ->
                val engine = preferences.offlineNeuralEngine
                if (preferences.autoProcessWithKokoroOnImport && OfflineModelRegistry.isEngineReady(context, engine)) {
                    BookAudioProcessor.startKokoroBookProcessing(
                        context = context,
                        bookId = importedBook.id,
                        kokoroVoice = preferences.kokoroVoice,
                        expressiveness = preferences.expressiveness,
                        baseSpeed = preferences.speedMultiplier,
                        enabledTones = preferences.enabledTones,
                        startChapterIndex = importedBook.currentChapterIndex,
                        maxChaptersAhead = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
                        offlineEngine = engine,
                        pocketVoice = preferences.pocketVoice,
                        kittenVoice = preferences.kittenVoice
                    )
                }
            }
        }
    }

    fun launchDocumentPicker() {
        documentPickerLauncher.launch(
            arrayOf(
                "application/epub+zip",
                "application/pdf",
                "text/plain",
                "text/markdown",
                "*/*"
            )
        )
    }

    // If launched from the lock-screen / shade media notification, open the active book
    LaunchedEffect(launchIntent) {
        val notifBookId = launchIntent?.getLongExtra(NarrationController.EXTRA_BOOK_ID, -1L) ?: -1L
        if (notifBookId > 0L) {
            val snap = NarrationController.state.value
            navController.navigate("reader/$notifBookId/${snap.chapterIndex}/${snap.paragraphIndex}") {
                launchSingleTop = true
            }
        }
    }

    val isTopLevelRoute = currentRoute == ROUTE_LIBRARY ||
        currentRoute == ROUTE_BOOKMARKS ||
        currentRoute == ROUTE_SETTINGS

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            floatingActionButton = {
                if (currentRoute == ROUTE_LIBRARY && books.isNotEmpty()) {
                    ExtendedFloatingActionButton(
                        onClick = ::launchDocumentPicker,
                        icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                        text = { Text(stringResource(R.string.action_import_book)) },
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier
                            .padding(bottom = if (narration.isVisible) 68.dp else 0.dp)
                            .testTag("fab_import_book")
                    )
                }
            },
            bottomBar = {
                if (isTopLevelRoute && !useRail) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.navigationBars)
                    ) {
                        AnimatedVisibility(visible = narration.isVisible) {
                            MiniPlayerBar(
                                snapshot = narration,
                                onTogglePlay = {
                                    NarrationController.sendAction(context, NarrationController.ACTION_TOGGLE)
                                },
                                onSkipSection = {
                                    NarrationController.sendAction(context, NarrationController.ACTION_NEXT_CHAPTER)
                                },
                                onExpand = { showStudioSheet = true },
                                onClose = { NarrationController.stop(context) }
                            )
                        }
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 2.dp
                        ) {
                            NavigationBarItem(
                                selected = currentRoute == ROUTE_LIBRARY,
                                onClick = {
                                    navController.navigate(ROUTE_LIBRARY) {
                                        popUpTo(ROUTE_LIBRARY) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (currentRoute == ROUTE_LIBRARY) Icons.Rounded.LibraryBooks
                                        else Icons.Outlined.LibraryBooks,
                                        contentDescription = null
                                    )
                                },
                                label = { Text(stringResource(R.string.nav_library)) },
                                modifier = Modifier.testTag("nav_library")
                            )
                            NavigationBarItem(
                                selected = currentRoute == ROUTE_BOOKMARKS,
                                onClick = {
                                    navController.navigate(ROUTE_BOOKMARKS) {
                                        popUpTo(ROUTE_LIBRARY)
                                        launchSingleTop = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (currentRoute == ROUTE_BOOKMARKS) Icons.Rounded.Bookmark
                                        else Icons.Outlined.BookmarkBorder,
                                        contentDescription = null
                                    )
                                },
                                label = { Text(stringResource(R.string.nav_bookmarks)) },
                                modifier = Modifier.testTag("nav_bookmarks")
                            )
                            NavigationBarItem(
                                selected = currentRoute == ROUTE_SETTINGS,
                                onClick = {
                                    mainViewModel.refreshCacheSize()
                                    navController.navigate(ROUTE_SETTINGS) {
                                        popUpTo(ROUTE_LIBRARY)
                                        launchSingleTop = true
                                    }
                                },
                                icon = {
                                    Icon(
                                        imageVector = if (currentRoute == ROUTE_SETTINGS) Icons.Rounded.Settings
                                        else Icons.Outlined.Settings,
                                        contentDescription = null
                                    )
                                },
                                label = { Text(stringResource(R.string.nav_settings)) },
                                modifier = Modifier.testTag("nav_settings")
                            )
                        }
                    }
                } else if (!isTopLevelRoute && narration.isVisible) {
                    Box(modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)) {
                        MiniPlayerBar(
                            snapshot = narration,
                            onTogglePlay = {
                                NarrationController.sendAction(context, NarrationController.ACTION_TOGGLE)
                            },
                            onSkipSection = {
                                NarrationController.sendAction(context, NarrationController.ACTION_NEXT_CHAPTER)
                            },
                            onExpand = { showStudioSheet = true },
                            onClose = { NarrationController.stop(context) }
                        )
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (isTopLevelRoute && useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        NavigationRailItem(
                            selected = currentRoute == ROUTE_LIBRARY,
                            onClick = {
                                navController.navigate(ROUTE_LIBRARY) {
                                    popUpTo(ROUTE_LIBRARY) { inclusive = true }
                                    launchSingleTop = true
                                }
                            },
                            icon = { Icon(Icons.Rounded.LibraryBooks, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_library)) }
                        )
                        NavigationRailItem(
                            selected = currentRoute == ROUTE_BOOKMARKS,
                            onClick = {
                                navController.navigate(ROUTE_BOOKMARKS) {
                                    popUpTo(ROUTE_LIBRARY)
                                    launchSingleTop = true
                                }
                            },
                            icon = { Icon(Icons.Rounded.Bookmark, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_bookmarks)) }
                        )
                        NavigationRailItem(
                            selected = currentRoute == ROUTE_SETTINGS,
                            onClick = {
                                mainViewModel.refreshCacheSize()
                                navController.navigate(ROUTE_SETTINGS) {
                                    popUpTo(ROUTE_LIBRARY)
                                    launchSingleTop = true
                                }
                            },
                            icon = { Icon(Icons.Rounded.Settings, contentDescription = null) },
                            label = { Text(stringResource(R.string.nav_settings)) }
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Box(modifier = Modifier.weight(1f)) {
                        NavHost(
                            navController = navController,
                            startDestination = ROUTE_LIBRARY
                        ) {
                            composable(ROUTE_LIBRARY) {
                                LibraryScreen(
                                    books = books,
                                    storedTrackCounts = storedTrackCounts,
                                    processingStates = processingStates,
                                    importState = importState,
                                    currentTheme = preferences.theme,
                                    onCycleTheme = {
                                        val next = when (preferences.theme) {
                                            ReadingTheme.PAPER -> ReadingTheme.SEPIA
                                            ReadingTheme.SEPIA -> ReadingTheme.NIGHT
                                            ReadingTheme.NIGHT -> ReadingTheme.PAPER
                                        }
                                        mainViewModel.setTheme(next)
                                    },
                                    onImportClick = ::launchDocumentPicker,
                                    onDismissImportState = mainViewModel::clearImportState,
                                    onOpenBook = { book ->
                                        navController.navigate(
                                            "reader/${book.id}/${book.currentChapterIndex}/${book.currentParagraphIndex}"
                                        )
                                    },
                                    onPlayBook = { book ->
                                        requestAndStartNarration(
                                            book.id,
                                            book.currentChapterIndex,
                                            book.currentParagraphIndex
                                        )
                                    },
                                    onPauseProcessing = mainViewModel::pauseBookProcessing,
                                    onResumeProcessing = { book ->
                                        val prev = processingStates[book.id]
                                        if (prev?.engine == ProcessingEngine.GEMINI_AI) {
                                            BookAudioProcessor.startBookProcessing(
                                                context = context,
                                                libraryRepo = app.libraryRepository,
                                                bookId = book.id,
                                                voicePersona = preferences.geminiVoice,
                                                expressiveness = preferences.expressiveness,
                                                enabledTones = preferences.enabledTones,
                                                metadataOnly = prev.isMetadataOnly,
                                                replaceExisting = true
                                            )
                                        } else {
                                            BookAudioProcessor.startKokoroBookProcessing(
                                                context = context,
                                                bookId = book.id,
                                                kokoroVoice = preferences.kokoroVoice,
                                                expressiveness = preferences.expressiveness,
                                                baseSpeed = preferences.speedMultiplier,
                                                enabledTones = preferences.enabledTones,
                                                startChapterIndex = book.currentChapterIndex,
                                                maxChaptersAhead = KokoroChapterWindowPlanner.DEFAULT_NEXT_CHAPTERS_AHEAD,
                                                offlineEngine = preferences.offlineNeuralEngine,
                                                pocketVoice = preferences.pocketVoice,
                                                kittenVoice = preferences.kittenVoice,
                                                replaceExisting = true
                                            )
                                        }
                                    },
                                    onDeleteBook = { bookId ->
                                        mainViewModel.pauseBookProcessing(bookId)
                                        mainViewModel.deleteBook(bookId)
                                        uiScope.launch(Dispatchers.IO) {
                                            KokoroBookProcessor.cleanupBookWorkDir(context, bookId)
                                        }
                                    }
                                )
                            }

                            composable(ROUTE_BOOKMARKS) {
                                BookmarksScreen(
                                    bookmarks = bookmarks,
                                    onOpenBookmark = { bm ->
                                        navController.navigate(
                                            "reader/${bm.bookId}/${bm.chapterIndex}/${bm.paragraphIndex}"
                                        )
                                    },
                                    onDeleteBookmark = mainViewModel::deleteBookmark
                                )
                            }

                            composable(ROUTE_SETTINGS) {
                                SettingsScreen(
                                    preferences = preferences,
                                    cacheSizeBytes = cacheSizeBytes,
                                    kokoroModelState = kokoroModelState,
                                    pocketModelState = pocketModelState,
                                    kittenModelState = kittenModelState,
                                    availablePocketVoices = availablePocketVoices,
                                    pocketDiagnostics = remember(preferences.pocketSpeedProfile, narration.isPlaying, narration.paragraphIndex) {
                                        KokoroTtsEngine.shared.currentPocketDiagnostics(context, preferences.pocketSpeedProfile)
                                    },
                                    onSelectTheme = mainViewModel::setTheme,
                                    onSelectVoiceMode = mainViewModel::setVoiceMode,
                                    onSelectGeminiVoice = mainViewModel::setGeminiVoice,
                                    onSelectOfflineEngine = mainViewModel::setOfflineNeuralEngine,
                                    onSelectKokoroVoice = mainViewModel::setKokoroVoice,
                                    onSelectPocketVoice = mainViewModel::setPocketVoice,
                                    onSelectPocketSpeedProfile = mainViewModel::setPocketSpeedProfile,
                                    onSelectKittenVoice = mainViewModel::setKittenVoice,
                                    onSelectExpressiveness = mainViewModel::setExpressiveness,
                                    onToggleTone = mainViewModel::toggleTone,
                                    onToggleProsodyLens = mainViewModel::setProsodyLens,
                                    onToggleAutoScroll = mainViewModel::setAutoScroll,
                                    onToggleSinglePassLiveProsody = mainViewModel::setSinglePassLiveProsody,
                                    onToggleAllowAndroidFallback = mainViewModel::setAllowAndroidTtsFallback,
                                    onToggleAutoProcessKokoro = mainViewModel::setAutoProcessWithKokoroOnImport,
                                    onDownloadEngine = { engine -> OfflineModelRegistry.startDownload(context, engine) },
                                    onCancelEngine = { engine -> OfflineModelRegistry.cancelDownload(context, engine) },
                                    onDeleteEngine = { engine ->
                                        uiScope.launch { OfflineModelRegistry.deleteModel(context, engine) }
                                    },
                                    onClearCache = mainViewModel::clearAudioCache
                                )
                            }

                            composable(
                                route = ROUTE_READER,
                                arguments = listOf(
                                    navArgument("bookId") { type = NavType.LongType },
                                    navArgument("chapterIdx") { type = NavType.IntType },
                                    navArgument("paraIdx") { type = NavType.IntType }
                                )
                            ) { entry ->
                                val bookId = entry.arguments?.getLong("bookId") ?: return@composable
                                val paraIdx = entry.arguments?.getInt("paraIdx") ?: 0
                                val readerViewModel: ReaderViewModel = viewModel(
                                    key = "reader_$bookId",
                                    factory = ReaderViewModel.Factory(bookId, app.libraryRepository)
                                )
                                ReaderScreen(
                                    bookId = bookId,
                                    initialParagraphIndex = paraIdx,
                                    viewModel = readerViewModel,
                                    preferences = preferences,
                                    narration = narration,
                                    kokoroReady = activeOfflineReady,
                                    onBack = { navController.popBackStack() },
                                    onOpenTypography = { showTypographySheet = true },
                                    onToggleProsodyLens = mainViewModel::setProsodyLens,
                                    onPlayFromHere = { chIdx, pIdx ->
                                        requestAndStartNarration(bookId, chIdx, pIdx)
                                    },
                                    onRetryAi = {
                                        NarrationController.sendAction(context, NarrationController.ACTION_RETRY_AI)
                                    }
                                )
                            }
                        }
                    }

                    if (isTopLevelRoute && useRail && narration.isVisible) {
                        MiniPlayerBar(
                            snapshot = narration,
                            onTogglePlay = {
                                NarrationController.sendAction(context, NarrationController.ACTION_TOGGLE)
                            },
                            onSkipSection = {
                                NarrationController.sendAction(context, NarrationController.ACTION_NEXT_CHAPTER)
                            },
                            onExpand = { showStudioSheet = true },
                            onClose = { NarrationController.stop(context) }
                        )
                    }
                }
            }
        }
    }

    if (showStudioSheet) {
        NarrationStudioSheet(
            snapshot = narration,
            preferences = preferences,
            availablePocketVoices = availablePocketVoices,
            onDismiss = { showStudioSheet = false },
            onTogglePlay = {
                NarrationController.sendAction(context, NarrationController.ACTION_TOGGLE)
            },
            onPrev = {
                NarrationController.sendAction(context, NarrationController.ACTION_PREV)
            },
            onNext = {
                NarrationController.sendAction(context, NarrationController.ACTION_NEXT)
            },
            onPrevSection = {
                NarrationController.sendAction(context, NarrationController.ACTION_PREV_CHAPTER)
            },
            onNextSection = {
                NarrationController.sendAction(context, NarrationController.ACTION_NEXT_CHAPTER)
            },
            onRetryAi = {
                NarrationController.sendAction(context, NarrationController.ACTION_RETRY_AI)
            },
            onSelectVoiceMode = mainViewModel::setVoiceMode,
            onSelectGeminiVoice = mainViewModel::setGeminiVoice,
            onSelectOfflineEngine = mainViewModel::setOfflineNeuralEngine,
            onSelectKokoroVoice = mainViewModel::setKokoroVoice,
            onSelectPocketVoice = mainViewModel::setPocketVoice,
            onSelectKittenVoice = mainViewModel::setKittenVoice,
            onSelectSpeed = mainViewModel::setSpeed,
            onSelectExpressiveness = mainViewModel::setExpressiveness,
            onToggleTone = mainViewModel::toggleTone,
            onToggleAllowAndroidFallback = mainViewModel::setAllowAndroidTtsFallback,
            onSelectSleepTimer = { option ->
                NarrationController.setSleepTimer(context, option)
            }
        )
    }

    if (showTypographySheet) {
        TypographyThemeSheet(
            preferences = preferences,
            onDismiss = { showTypographySheet = false },
            onSelectTheme = mainViewModel::setTheme,
            onFontSizeChange = mainViewModel::setFontSize,
            onLineHeightChange = mainViewModel::setLineHeight,
            onMarginChange = mainViewModel::setMargin,
            onToggleProsodyLens = mainViewModel::setProsodyLens,
            onToggleAutoScroll = mainViewModel::setAutoScroll
        )
    }
}
