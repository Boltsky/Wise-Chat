package com.rizzwise.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.rizzwise.app.data.preferences.ThemeMode
import com.rizzwise.app.ui.RizzWiseViewModel
import com.rizzwise.app.ui.screens.analysis.AnalysisScreen
import com.rizzwise.app.ui.screens.customstyles.CustomStylesScreen
import com.rizzwise.app.ui.screens.history.HistoryScreen
import com.rizzwise.app.ui.screens.home.HomeScreen
import com.rizzwise.app.ui.screens.onboarding.OnboardingScreen
import com.rizzwise.app.ui.screens.providers.ProviderConfigScreen
import com.rizzwise.app.ui.screens.replies.RepliesScreen
import com.rizzwise.app.ui.screens.settings.SettingsScreen
import com.rizzwise.app.ui.screens.starters.ConversationStartersScreen
import com.rizzwise.app.ui.screens.styles.StyleSelectorScreen

object Routes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val ANALYSIS = "analysis"
    const val STYLES = "styles"
    const val REPLIES = "replies"
    const val PROVIDERS = "providers"
    const val CUSTOM_STYLES = "custom_styles"
    const val SETTINGS = "settings"
    const val HISTORY = "history"
    const val STARTERS = "starters"
}

@Composable
fun RizzWiseNavHost(
    viewModel: RizzWiseViewModel,
    startDestination: String = Routes.HOME,
    navController: NavHostController = rememberNavController()
) {
    val uiState by viewModel.uiState.collectAsState()
    val providers by viewModel.providers.collectAsState()
    val customPresets by viewModel.customPresets.collectAsState()
    val historyEntries by viewModel.historyEntries.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.navigationEvents.collect { route ->
            navController.navigate(route)
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(
                onFinish = {
                    viewModel.completeOnboarding()
                    navController.navigate(Routes.HOME) {
                        popUpTo(Routes.ONBOARDING) { inclusive = true }
                    }
                }
            )
        }

        composable(Routes.HOME) {
            val context = LocalContext.current
            HomeScreen(
                uiState = uiState,
                onToggleOverlay = { viewModel.setOverlayEnabled(it) },
                onImageSelected = { uri -> viewModel.processImageUri(uri) },
                onStyleSelected = { style -> viewModel.selectStyle(style) },
                onNavigateToAnalysis = { navController.navigate(Routes.ANALYSIS) },
                onNavigateToProviders = { navController.navigate(Routes.PROVIDERS) },
                onNavigateToStyles = { navController.navigate(Routes.STYLES) },
                onNavigateToCustomStyles = { navController.navigate(Routes.CUSTOM_STYLES) },
                onNavigateToHistory = { navController.navigate(Routes.HISTORY) },
                onNavigateToSettings = { navController.navigate(Routes.SETTINGS) },
                onNavigateToStarters = { navController.navigate(Routes.STARTERS) },
                onReviewUpdateClicked = { viewModel.showUpdateDialog() },
                onDismissUpdateBanner = { viewModel.dismissUpdateBanner() },
                onUpdateNow = { viewModel.downloadAndInstallUpdate(context) },
                onOpenUpdateInBrowser = { viewModel.openUpdateInBrowser(context) },
                onDismissUpdateDialog = { viewModel.dismissUpdateDialog() }
            )
        }

        composable(Routes.ANALYSIS) {
            AnalysisScreen(
                uiState = uiState,
                onTargetMessageSelected = { id -> viewModel.setTargetMessage(id) },
                onSelectTargetStreak = { viewModel.setTargetStreak() },
                onMessageEdited = { id, text -> viewModel.updateMessageText(id, text) },
                onContinueToStyles = { navController.navigate(Routes.STYLES) },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.STYLES) {
            StyleSelectorScreen(
                uiState = uiState,
                onStyleCustomizationChanged = { cust -> viewModel.updateStyleCustomization(cust) },
                onGenerateClicked = {
                    viewModel.generateReplies()
                    navController.navigate(Routes.REPLIES)
                },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.REPLIES) {
            RepliesScreen(
                uiState = uiState,
                onCopyReply = { suggestion -> viewModel.onReplyCopied(suggestion) },
                onRefineReply = { original, type -> viewModel.refineReply(original, type) },
                onRegenerate = { viewModel.generateReplies() },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.PROVIDERS) {
            val context = LocalContext.current
            ProviderConfigScreen(
                providers = providers,
                initialOAuthClientId = viewModel.getConfiguredGoogleOAuthClientId(),
                onSaveProvider = { config -> viewModel.saveProvider(config) },
                onSetDefaultProvider = { id -> viewModel.setDefaultProvider(id) },
                onDeleteProvider = { id -> viewModel.deleteProvider(id) },
                onTestConnection = { config -> viewModel.testProviderConnection(config) },
                onRequestNativeGoogleSignIn = { id -> viewModel.requestNativeGoogleSignIn(id) },
                onHandleNativeGoogleResult = { id, intent -> viewModel.handleNativeGoogleSignInResult(id, intent) },
                onLaunchBrowserGoogleOAuth = { id, clientId -> viewModel.launchBrowserGoogleOAuth(context, id, clientId) },
                onSignOutGoogle = { id -> viewModel.signOutGoogleAccount(id) },
                onClearApiKey = { id -> viewModel.clearProviderApiKey(id) },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.CUSTOM_STYLES) {
            CustomStylesScreen(
                presets = customPresets,
                onSavePreset = { preset -> viewModel.saveCustomPreset(preset) },
                onDeletePreset = { id -> viewModel.deleteCustomPreset(id) },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.SETTINGS) {
            val context = LocalContext.current
            val themeMode by viewModel.themeMode.collectAsState()
            SettingsScreen(
                uiState = uiState,
                themeMode = themeMode,
                onSetThemeMode = { viewModel.setThemeMode(it) },
                onNavigateToProviders = { navController.navigate(Routes.PROVIDERS) },
                onDisconnectProvider = { viewModel.disconnectActiveProvider() },
                onToggleOverlay = { viewModel.setOverlayEnabled(it) },
                onSetVisionFirstMode = { viewModel.setVisionFirstMode(it) },
                onClearHistory = { viewModel.clearAllHistory() },
                onCheckForUpdates = { viewModel.checkForUpdates(manual = true) },
                onSetAutoUpdate = { viewModel.setAutoUpdateEnabled(it) },
                onSetUpdateChannel = { viewModel.setUpdateChannel(it) },
                onUpdateNow = { viewModel.downloadAndInstallUpdate(context) },
                onOpenUpdateInBrowser = { viewModel.openUpdateInBrowser(context) },
                onDismissUpdateDialog = { viewModel.dismissUpdateDialog() },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.HISTORY) {
            HistoryScreen(
                entries = historyEntries,
                onDeleteEntry = { entry -> viewModel.deleteHistoryEntry(entry) },
                onNavigateBack = { navController.popBackStack() }
            )
        }

        composable(Routes.STARTERS) {
            ConversationStartersScreen(
                uiState = uiState,
                onCategorySelected = { cat -> viewModel.selectStarterCategory(cat) },
                onTopicChanged = { text -> viewModel.setStarterTopic(text) },
                onGenerateClicked = { viewModel.generateStarters() },
                onStarterCopied = { starter -> viewModel.onStarterCopied(starter) },
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}
