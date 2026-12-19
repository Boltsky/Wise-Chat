package com.rizzwise.app.engine.provider

import com.rizzwise.app.data.repository.ProviderRepository
import com.rizzwise.app.domain.model.AiProviderConfig
import com.rizzwise.app.domain.model.AuthMode
import com.rizzwise.app.domain.model.ConversationStarter
import com.rizzwise.app.domain.model.CuratedStartersLibrary
import com.rizzwise.app.domain.model.ProviderType
import com.rizzwise.app.domain.model.ReplyGenerationResponse
import com.rizzwise.app.engine.auth.GoogleAuthManager

class ProviderCoordinator(
    private val providerRepository: ProviderRepository,
    private val googleAuthManager: GoogleAuthManager? = null
) {

    fun createProvider(config: AiProviderConfig): AiProvider {
        return when (config.type) {
            ProviderType.GEMINI -> GeminiProvider(
                config = config,
                oauthTokenProvider = googleAuthManager?.let { auth ->
                    { forceRefresh -> auth.getValidAccessToken(config.id, forceRefresh) }
                }
            )
            ProviderType.OPENAI -> OpenAiProvider(config)
            ProviderType.CLAUDE -> AnthropicProvider(config)
            ProviderType.OPENAI_COMPATIBLE -> OpenAiCompatibleProvider(config)
            ProviderType.CUSTOM_REST -> CustomRestProvider(config)
        }
    }

    suspend fun generateReplies(params: GenerateRepliesParams): Result<ReplyGenerationResponse> {
        val providers = providerRepository.getProviders().filter { it.isEnabled }
        val active = providerRepository.getActiveProvider()

        val primary = createProvider(active)
        val primaryResult = primary.generateReplies(params)
        if (primaryResult.isSuccess) {
            return primaryResult
        }

        // Same-provider credential failover (e.g. API Key hit 429 -> retry via signed-in Google Account, or vice versa)
        val alternateConfig = buildAlternateCredentialConfig(active)
        if (alternateConfig != null && isQuotaOrAuthError(primaryResult.exceptionOrNull())) {
            val altResult = createProvider(alternateConfig).generateReplies(params)
            if (altResult.isSuccess) {
                return altResult
            }
        }

        // Attempt fallback to secondary enabled provider if available
        val secondary = providers.firstOrNull {
            it.id != active.id && (it.apiKey.isNotBlank() || it.hasGoogleOAuth)
        }
        if (secondary != null) {
            val fallbackProvider = createProvider(secondary)
            val fallbackResult = fallbackProvider.generateReplies(params)
            if (fallbackResult.isSuccess) {
                return fallbackResult
            }
        }

        return primaryResult
    }

    suspend fun refineReply(params: RefineReplyParams): Result<ReplyGenerationResponse> {
        val active = providerRepository.getActiveProvider()
        val provider = createProvider(active)
        val primaryResult = provider.refineReply(params)
        if (primaryResult.isSuccess) return primaryResult

        val alternateConfig = buildAlternateCredentialConfig(active)
        if (alternateConfig != null && isQuotaOrAuthError(primaryResult.exceptionOrNull())) {
            val altResult = createProvider(alternateConfig).refineReply(params)
            if (altResult.isSuccess) return altResult
        }
        return primaryResult
    }

    suspend fun generateConversationStarters(params: GenerateStartersParams): Result<List<ConversationStarter>> {
        val providers = providerRepository.getProviders().filter { it.isEnabled }
        val active = providerRepository.getActiveProvider()

        val primary = createProvider(active)
        val primaryResult = primary.generateConversationStarters(params)

        if (primaryResult.isSuccess && primaryResult.getOrNull()?.isNotEmpty() == true) {
            return primaryResult
        }

        val alternateConfig = buildAlternateCredentialConfig(active)
        if (alternateConfig != null && isQuotaOrAuthError(primaryResult.exceptionOrNull())) {
            val altResult = createProvider(alternateConfig).generateConversationStarters(params)
            if (altResult.isSuccess && altResult.getOrNull()?.isNotEmpty() == true) {
                return altResult
            }
        }

        // Secondary fallback
        val secondary = providers.firstOrNull {
            it.id != active.id && (it.apiKey.isNotBlank() || it.hasGoogleOAuth)
        }
        if (secondary != null) {
            val fallbackProvider = createProvider(secondary)
            val fallbackResult = fallbackProvider.generateConversationStarters(params)
            if (fallbackResult.isSuccess && fallbackResult.getOrNull()?.isNotEmpty() == true) {
                return fallbackResult
            }
        }

        // Curated library fallback ensures zero disappointment
        val curated = CuratedStartersLibrary.getByCategory(params.category).take(4)
        return Result.success(curated)
    }

    companion object {
        fun buildAlternateCredentialConfig(config: AiProviderConfig): AiProviderConfig? {
            if (config.type != ProviderType.GEMINI) return null
            return when (config.authMode) {
                AuthMode.GOOGLE_OAUTH -> if (config.apiKey.isNotBlank()) config.copy(authMode = AuthMode.BYOK) else null
                AuthMode.BYOK, AuthMode.SERVICE_ACCOUNT -> if (config.hasGoogleOAuth) config.copy(authMode = AuthMode.GOOGLE_OAUTH) else null
            }
        }

        fun isQuotaOrAuthError(ex: Throwable?): Boolean {
            val msg = ex?.message?.lowercase() ?: return false
            return msg.contains("quota") ||
                msg.contains("rate limit") ||
                msg.contains("429") ||
                msg.contains("resource_exhausted") ||
                msg.contains("authentication") ||
                msg.contains("api key")
        }
    }
}
