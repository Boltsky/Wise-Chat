package com.rizzwise.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rizzwise.app.BuildConfig
import com.rizzwise.app.RizzWiseApp
import com.rizzwise.app.data.local.entity.HistoryEntity
import com.rizzwise.app.data.preferences.ThemeMode
import com.rizzwise.app.domain.model.*
import com.rizzwise.app.engine.ocr.MlKitOcrEngine
import com.rizzwise.app.engine.provider.GenerateRepliesParams
import com.rizzwise.app.engine.provider.RefineReplyParams
import com.rizzwise.app.engine.update.AppUpdateDownloader
import com.rizzwise.app.overlay.OverlayService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class RizzWiseUiState(
    val conversationContext: ConversationContext? = null,
    val selectedStyle: ReplyStyle = ReplyStyle.CASUAL,
    val styleCustomization: StyleCustomization = StyleCustomization(),
    val suggestions: List<ReplySuggestion> = emptyList(),
    val isAnalyzingImage: Boolean = false,
    val isGeneratingReplies: Boolean = false,
    val activeProvider: AiProviderConfig? = null,
    val isOverlayEnabled: Boolean = false,
    val isOverlayPermissionGranted: Boolean = false,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val selectedStarterCategory: StarterCategory = StarterCategory.SWEET_AWW,
    val startersList: List<ConversationStarter> = CuratedStartersLibrary.getByCategory(StarterCategory.SWEET_AWW),
    val isGeneratingStarters: Boolean = false,
    val starterTopicInput: String = "",
    val updateInfo: AppUpdateInfo? = null,
    val isCheckingUpdate: Boolean = false,
    val showUpdateDialog: Boolean = false,
    val isUpdateBannerDismissed: Boolean = false,
    val isDownloadingUpdate: Boolean = false,
    val updateDownloadProgress: Int? = null,
    val updateCheckMessage: String? = null,
    val autoUpdateEnabled: Boolean = true,
    val updateChannel: UpdateChannel = UpdateChannel.STABLE,
    val lastUpdateCheckedTime: Long = 0L,
    val visionFirstMode: Boolean = true
)

class RizzWiseViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as RizzWiseApp
    private val ocrEngine = MlKitOcrEngine()

    private val _uiState = MutableStateFlow(RizzWiseUiState())
    val uiState: StateFlow<RizzWiseUiState> = _uiState.asStateFlow()

    private val _navigationChannel = Channel<String>(Channel.BUFFERED)
    val navigationEvents = _navigationChannel.receiveAsFlow()

    val providers: StateFlow<List<AiProviderConfig>> = app.providerRepository.providersFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val customPresets: StateFlow<List<CustomPersonaPreset>> = app.styleRepository.customPresetsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val historyEntries: StateFlow<List<HistoryEntity>> = app.historyRepository.getAllHistory()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val themeMode: StateFlow<ThemeMode> = app.preferencesManager.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), ThemeMode.SYSTEM)

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            app.preferencesManager.setThemeMode(mode)
        }
    }

    fun disconnectActiveProvider() {
        viewModelScope.launch {
            val current = _uiState.value.activeProvider
            if (current != null) {
                app.secureStorage.removeApiKey(current.id)
                val updated = current.copy(isEnabled = false)
                app.providerRepository.saveProvider(updated)
                observeActiveProvider()
                _uiState.update {
                    it.copy(successMessage = "Disconnected ${current.name} and removed API key.")
                }
            }
        }
    }

    init {
        checkOverlayStatus()
        observeActiveProvider()
        observeUpdatePreferences()
        checkAutoUpdateOnStartup()
        observeGoogleOAuthEvents()
    }

    private fun observeGoogleOAuthEvents() {
        viewModelScope.launch {
            app.googleAuthManager.oauthEvents.collect { result ->
                result.onSuccess { (providerId, tokens) ->
                    applyGoogleOAuthTokensToProvider(providerId, tokens)
                }.onFailure { ex ->
                    _uiState.update {
                        it.copy(errorMessage = ex.localizedMessage ?: "Google Sign-In failed.")
                    }
                }
            }
        }
    }

    fun handleGoogleOAuthRedirect(uri: Uri) {
        viewModelScope.launch {
            app.googleAuthManager.handleOAuthRedirect(uri)
        }
    }

    suspend fun requestNativeGoogleSignIn(providerId: String): com.rizzwise.app.engine.auth.NativeAuthStep {
        val step = app.googleAuthManager.requestNativeAuthorization(providerId)
        if (step is com.rizzwise.app.engine.auth.NativeAuthStep.Success) {
            applyGoogleOAuthTokensToProvider(providerId, step.tokens)
        }
        return step
    }

    suspend fun handleNativeGoogleSignInResult(
        providerId: String,
        intent: android.content.Intent?
    ): Result<com.rizzwise.app.data.security.GoogleOAuthTokens> {
        val result = app.googleAuthManager.handleNativeAuthorizationIntent(providerId, intent)
        result.onSuccess { tokens ->
            applyGoogleOAuthTokensToProvider(providerId, tokens)
        }
        return result
    }

    fun launchBrowserGoogleOAuth(
        context: android.content.Context,
        providerId: String,
        clientId: String
    ): Result<Unit> {
        return app.googleAuthManager.launchBrowserOAuth(context, providerId, clientId)
    }

    fun getConfiguredGoogleOAuthClientId(): String {
        return app.googleAuthManager.getConfiguredClientId()
    }

    fun clearProviderApiKey(providerId: String) {
        viewModelScope.launch {
            app.secureStorage.removeApiKey(providerId)
            val providers = app.providerRepository.getProviders()
            val target = providers.firstOrNull { it.id == providerId } ?: return@launch
            val updated = target.copy(
                apiKey = "",
                authMode = if (target.hasGoogleOAuth) AuthMode.GOOGLE_OAUTH else AuthMode.BYOK,
                isConnected = target.hasGoogleOAuth
            )
            app.providerRepository.saveProvider(updated)
            observeActiveProvider()
            _uiState.update {
                it.copy(successMessage = "Removed API key for ${target.name}.")
            }
        }
    }

    fun signOutGoogleAccount(providerId: String) {
        viewModelScope.launch {
            app.googleAuthManager.signOut(providerId)
            val providers = app.providerRepository.getProviders()
            val target = providers.firstOrNull { it.id == providerId } ?: return@launch
            val updated = target.copy(
                hasGoogleOAuth = false,
                oauthExpiresAtMs = 0L,
                accountEmail = null,
                authMode = if (target.apiKey.isNotBlank()) AuthMode.BYOK else AuthMode.SERVICE_ACCOUNT,
                isConnected = target.apiKey.isNotBlank()
            )
            app.providerRepository.saveProvider(updated)
            observeActiveProvider()
        }
    }

    private suspend fun applyGoogleOAuthTokensToProvider(
        providerId: String,
        tokens: com.rizzwise.app.data.security.GoogleOAuthTokens
    ) {
        val providers = app.providerRepository.getProviders()
        val target = providers.firstOrNull { it.id == providerId } ?: return
        val updated = target.copy(
            authMode = AuthMode.GOOGLE_OAUTH,
            accountEmail = tokens.accountEmail ?: target.accountEmail,
            hasGoogleOAuth = true,
            oauthExpiresAtMs = tokens.expiresAtMs,
            isConnected = true,
            isEnabled = true,
            isDefault = true
        )
        app.providerRepository.saveProvider(updated)
        app.providerRepository.setDefaultProvider(updated.id)
        observeActiveProvider()
        _uiState.update {
            it.copy(
                successMessage = "Signed in with Google (${tokens.accountEmail ?: "Connected"})",
                errorMessage = null
            )
        }
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            app.preferencesManager.setOnboardingCompleted(true)
        }
    }

    fun checkOverlayStatus() {
        val granted = Settings.canDrawOverlays(getApplication())
        _uiState.update { it.copy(isOverlayPermissionGranted = granted) }
        viewModelScope.launch {
            val enabled = app.preferencesManager.overlayEnabled.first()
            _uiState.update { it.copy(isOverlayEnabled = enabled && granted) }
            if (enabled && granted) {
                OverlayService.start(getApplication())
            }
        }
    }

    private fun observeActiveProvider() {
        viewModelScope.launch {
            val active = app.providerRepository.getActiveProvider()
            _uiState.update { it.copy(activeProvider = active) }
        }
    }

    fun setOverlayEnabled(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled && !Settings.canDrawOverlays(getApplication())) {
                _uiState.update {
                    it.copy(errorMessage = "Please grant the 'Display over other apps' permission first.")
                }
                return@launch
            }
            app.preferencesManager.setOverlayEnabled(enabled)
            _uiState.update { it.copy(isOverlayEnabled = enabled) }
            if (enabled) {
                OverlayService.start(getApplication())
            } else {
                OverlayService.stop(getApplication())
            }
        }
    }

    fun processImageUri(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isAnalyzingImage = true, errorMessage = null) }
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    try {
                        if (uri.scheme == "file" || uri.path?.startsWith("/") == true) {
                            val path = uri.path ?: ""
                            BitmapFactory.decodeFile(path) ?: run {
                                val stream = getApplication<Application>().contentResolver.openInputStream(uri)
                                BitmapFactory.decodeStream(stream)
                            }
                        } else {
                            val stream = getApplication<Application>().contentResolver.openInputStream(uri)
                            BitmapFactory.decodeStream(stream)
                        }
                    } catch (e: Exception) {
                        Log.e("RizzWiseVM", "Failed to open image URI: $uri", e)
                        null
                    }
                }
                if (bitmap != null) {
                    val result = ocrEngine.processImage(bitmap)
                    result.onSuccess { context ->
                        val visionFirst = _uiState.value.visionFirstMode
                        _uiState.update {
                            it.copy(
                                conversationContext = context.copy(isVisionPrimary = visionFirst),
                                isAnalyzingImage = false,
                                suggestions = emptyList()
                            )
                        }
                        _navigationChannel.trySend(com.rizzwise.app.ui.navigation.Routes.ANALYSIS)
                    }.onFailure { ex ->
                        _uiState.update {
                            it.copy(
                                isAnalyzingImage = false,
                                errorMessage = ex.localizedMessage ?: "Failed to read conversation text."
                            )
                        }
                    }
                } else {
                    _uiState.update {
                        it.copy(isAnalyzingImage = false, errorMessage = "Could not decode image.")
                    }
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(isAnalyzingImage = false, errorMessage = e.localizedMessage ?: "Error loading image.")
                }
            }
        }
    }

    fun setTargetMessage(messageId: String) {
        _uiState.update { state ->
            val updatedContext = state.conversationContext?.withTarget(messageId)
            state.copy(conversationContext = updatedContext)
        }
    }

    fun setTargetStreak() {
        _uiState.update { state ->
            val updatedContext = state.conversationContext?.withTargetStreak()
            state.copy(conversationContext = updatedContext)
        }
    }

    fun updateMessageText(messageId: String, newText: String) {
        _uiState.update { state ->
            val updatedContext = state.conversationContext?.updateMessageText(messageId, newText)
            state.copy(conversationContext = updatedContext)
        }
    }

    fun selectStyle(style: ReplyStyle) {
        _uiState.update {
            it.copy(
                selectedStyle = style,
                styleCustomization = it.styleCustomization.copy(selectedStyle = style)
            )
        }
    }

    fun updateStyleCustomization(customization: StyleCustomization) {
        _uiState.update {
            it.copy(
                selectedStyle = customization.selectedStyle,
                styleCustomization = customization
            )
        }
    }

    fun generateReplies(customPreset: CustomPersonaPreset? = null) {
        val context = _uiState.value.conversationContext ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingReplies = true, errorMessage = null) }
            val params = GenerateRepliesParams(
                conversationContext = context,
                styleOptions = _uiState.value.styleCustomization,
                customPreset = customPreset
            )
            val result = app.providerCoordinator.generateReplies(params)
            result.onSuccess { response ->
                _uiState.update { state ->
                    val updatedCtx = if (state.conversationContext?.isVisionPrimary == true &&
                        response.targetMessage.isNotBlank()
                    ) {
                        state.conversationContext.copy(visionDetectedTarget = response.targetMessage)
                    } else {
                        state.conversationContext
                    }
                    state.copy(
                        isGeneratingReplies = false,
                        conversationContext = updatedCtx,
                        suggestions = response.suggestions
                    )
                }
            }.onFailure { ex ->
                _uiState.update {
                    it.copy(
                        isGeneratingReplies = false,
                        errorMessage = ex.localizedMessage ?: "Failed to generate replies. Verify provider configuration."
                    )
                }
            }
        }
    }

    fun refineReply(originalText: String, type: RefinementType) {
        val context = _uiState.value.conversationContext ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingReplies = true, errorMessage = null) }
            val params = RefineReplyParams(
                originalReply = originalText,
                refinementType = type,
                conversationContext = context
            )
            val result = app.providerCoordinator.refineReply(params)
            result.onSuccess { response ->
                _uiState.update { state ->
                    val updatedCtx = if (state.conversationContext?.isVisionPrimary == true &&
                        response.targetMessage.isNotBlank()
                    ) {
                        state.conversationContext.copy(visionDetectedTarget = response.targetMessage)
                    } else {
                        state.conversationContext
                    }
                    state.copy(
                        isGeneratingReplies = false,
                        conversationContext = updatedCtx,
                        suggestions = response.suggestions
                    )
                }
            }.onFailure { ex ->
                _uiState.update {
                    it.copy(
                        isGeneratingReplies = false,
                        errorMessage = ex.localizedMessage ?: "Failed to refine reply."
                    )
                }
            }
        }
    }

    fun onReplyCopied(suggestion: ReplySuggestion) {
        viewModelScope.launch {
            val target = _uiState.value.conversationContext?.resolvedTargetText?.ifBlank { "Unknown" } ?: "Unknown"
            val provider = _uiState.value.activeProvider?.name ?: "Default"
            app.historyRepository.saveHistory(
                targetMessage = target,
                selectedReply = suggestion.text,
                style = suggestion.style.title,
                providerName = provider
            )
        }
    }

    fun saveProvider(config: AiProviderConfig) {
        viewModelScope.launch {
            app.providerRepository.saveProvider(config)
            observeActiveProvider()
        }
    }

    fun setDefaultProvider(id: String) {
        viewModelScope.launch {
            app.providerRepository.setDefaultProvider(id)
            observeActiveProvider()
        }
    }

    fun deleteProvider(id: String) {
        viewModelScope.launch {
            app.providerRepository.deleteProvider(id)
            observeActiveProvider()
        }
    }

    suspend fun testProviderConnection(config: AiProviderConfig): ProviderTestResult {
        val provider = app.providerCoordinator.createProvider(config)
        return provider.testConnection()
    }

    fun saveCustomPreset(preset: CustomPersonaPreset) {
        viewModelScope.launch {
            app.styleRepository.savePreset(preset)
        }
    }

    fun deleteCustomPreset(id: String) {
        viewModelScope.launch {
            app.styleRepository.deletePreset(id)
        }
    }

    fun deleteHistoryEntry(entry: HistoryEntity) {
        viewModelScope.launch {
            app.historyRepository.deleteHistory(entry)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch {
            app.historyRepository.clearAllHistory()
        }
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun selectStarterCategory(category: StarterCategory) {
        _uiState.update { state ->
            val starters = CuratedStartersLibrary.getByCategory(category)
            state.copy(selectedStarterCategory = category, startersList = starters)
        }
    }

    fun setStarterTopic(topic: String) {
        _uiState.update { it.copy(starterTopicInput = topic) }
    }

    fun generateStarters() {
        val category = _uiState.value.selectedStarterCategory
        val topic = _uiState.value.starterTopicInput
        viewModelScope.launch {
            _uiState.update { it.copy(isGeneratingStarters = true, errorMessage = null) }
            val params = com.rizzwise.app.engine.provider.GenerateStartersParams(
                category = category,
                profileOrTopic = topic.takeIf { it.isNotBlank() }
            )
            val result = app.providerCoordinator.generateConversationStarters(params)
            result.onSuccess { starters ->
                _uiState.update {
                    it.copy(
                        isGeneratingStarters = false,
                        startersList = starters
                    )
                }
            }.onFailure { ex ->
                val curated = CuratedStartersLibrary.getByCategory(category)
                _uiState.update {
                    it.copy(
                        isGeneratingStarters = false,
                        startersList = curated,
                        errorMessage = ex.localizedMessage ?: "Failed to generate AI openers, showing curated lines."
                    )
                }
            }
        }
    }

    fun onStarterCopied(starter: ConversationStarter) {
        viewModelScope.launch {
            val provider = if (starter.isAiGenerated) {
                _uiState.value.activeProvider?.name ?: "AI Assistant"
            } else {
                "RizzWise Curated Vault"
            }
            app.historyRepository.saveHistory(
                targetMessage = "Opener [${starter.category.title}]",
                selectedReply = starter.text,
                style = starter.tag.ifBlank { starter.category.title },
                providerName = provider
            )
        }
    }

    private fun observeUpdatePreferences() {
        viewModelScope.launch {
            combine(
                app.preferencesManager.autoUpdateCheckEnabled,
                app.preferencesManager.updateChannel,
                app.preferencesManager.lastUpdateCheckTimestamp,
                app.preferencesManager.visionFirstMode
            ) { autoCheck, channel, lastCheck, visionFirst ->
                listOf(autoCheck, channel, lastCheck, visionFirst)
            }.collect { values ->
                _uiState.update {
                    it.copy(
                        autoUpdateEnabled = values[0] as Boolean,
                        updateChannel = values[1] as UpdateChannel,
                        lastUpdateCheckedTime = values[2] as Long,
                        visionFirstMode = values[3] as Boolean
                    )
                }
            }
        }
    }

    private fun checkAutoUpdateOnStartup() {
        viewModelScope.launch {
            val autoCheck = app.preferencesManager.autoUpdateCheckEnabled.first()
            if (autoCheck) {
                checkForUpdates(manual = false)
            }
        }
    }

    fun checkForUpdates(manual: Boolean = false) {
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingUpdate = true, updateCheckMessage = null) }
            val channel = _uiState.value.updateChannel
            val result = app.updateRepository.checkForUpdate(channel = channel, force = manual)

            result.onSuccess { checkResult ->
                when (checkResult) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        _uiState.update {
                            it.copy(
                                isCheckingUpdate = false,
                                updateInfo = checkResult.updateInfo,
                                showUpdateDialog = true,
                                isUpdateBannerDismissed = false,
                                updateCheckMessage = "New update available: v${checkResult.updateInfo.remoteVersionName}"
                            )
                        }
                    }
                    is UpdateCheckResult.UpToDate -> {
                        _uiState.update {
                            it.copy(
                                isCheckingUpdate = false,
                                updateInfo = checkResult.latestInfo,
                                showUpdateDialog = false,
                                updateCheckMessage = if (manual) "RizzWise is up to date (v${BuildConfig.VERSION_NAME})" else null
                            )
                        }
                    }
                    is UpdateCheckResult.Error -> {
                        _uiState.update {
                            it.copy(
                                isCheckingUpdate = false,
                                updateCheckMessage = if (manual) "Update check failed: ${checkResult.message}" else null
                            )
                        }
                    }
                }
            }.onFailure { ex ->
                _uiState.update {
                    it.copy(
                        isCheckingUpdate = false,
                        updateCheckMessage = if (manual) "Could not connect to GitHub: ${ex.localizedMessage ?: "Network error"}" else null
                    )
                }
            }
        }
    }

    fun showUpdateDialog() {
        _uiState.update { it.copy(showUpdateDialog = true) }
    }

    fun dismissUpdateDialog() {
        val info = _uiState.value.updateInfo
        _uiState.update { it.copy(showUpdateDialog = false) }
        if (info != null) {
            viewModelScope.launch {
                app.preferencesManager.setDismissedUpdateVersionCode(info.remoteVersionCode)
            }
        }
    }

    fun dismissUpdateBanner() {
        _uiState.update { it.copy(isUpdateBannerDismissed = true) }
    }

    fun downloadAndInstallUpdate(context: android.content.Context) {
        val info = _uiState.value.updateInfo ?: return
        if (_uiState.value.isDownloadingUpdate) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isDownloadingUpdate = true,
                    updateDownloadProgress = 0,
                    errorMessage = null
                )
            }

            val result = AppUpdateDownloader.downloadAndInstallInApp(
                context = context,
                downloadUrl = info.downloadUrl,
                versionName = info.remoteVersionName,
                onProgress = { percent ->
                    _uiState.update { it.copy(updateDownloadProgress = percent) }
                }
            )

            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateDownloadProgress = null,
                        showUpdateDialog = false
                    )
                }
            }.onFailure { ex ->
                _uiState.update {
                    it.copy(
                        isDownloadingUpdate = false,
                        updateDownloadProgress = null,
                        errorMessage = ex.localizedMessage ?: "In-app update download failed."
                    )
                }
            }
        }
    }

    fun openUpdateInBrowser(context: android.content.Context) {
        val info = _uiState.value.updateInfo ?: return
        AppUpdateDownloader.openInBrowser(context, info.githubUrl.ifBlank { info.downloadUrl })
        _uiState.update { it.copy(showUpdateDialog = false) }
    }

    fun setAutoUpdateEnabled(enabled: Boolean) {
        viewModelScope.launch {
            app.preferencesManager.setAutoUpdateCheckEnabled(enabled)
        }
    }

    fun setUpdateChannel(channel: UpdateChannel) {
        viewModelScope.launch {
            app.preferencesManager.setUpdateChannel(channel)
        }
    }

    fun setVisionFirstMode(enabled: Boolean) {
        viewModelScope.launch {
            app.preferencesManager.setVisionFirstMode(enabled)
        }
    }
}
