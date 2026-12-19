package com.rizzwise.app.engine.provider

import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import com.rizzwise.app.domain.model.*
import com.rizzwise.app.engine.prompt.PromptBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiProvider(
    override val config: AiProviderConfig,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(config.timeoutSeconds.toLong(), TimeUnit.SECONDS)
        .readTimeout(config.timeoutSeconds.toLong(), TimeUnit.SECONDS)
        .build(),
    private val oauthTokenProvider: (suspend (forceRefresh: Boolean) -> String?)? = null
) : AiProvider {

    private val moshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()

    private enum class ResolvedAuthKind { OAUTH_BEARER, API_KEY }
    private data class ResolvedAuth(val kind: ResolvedAuthKind, val credential: String)

    private suspend fun resolveAuth(forceRefreshOAuth: Boolean = false): Result<ResolvedAuth> {
        if (config.authMode == AuthMode.GOOGLE_OAUTH) {
            val token = oauthTokenProvider?.invoke(forceRefreshOAuth)
            if (!token.isNullOrBlank()) {
                return Result.success(ResolvedAuth(ResolvedAuthKind.OAUTH_BEARER, token))
            }
            if (config.apiKey.isNotBlank()) {
                return Result.success(ResolvedAuth(ResolvedAuthKind.API_KEY, config.apiKey.trim()))
            }
            return Result.failure(
                SecurityException("Google Account session expired. Please sign in again in Settings -> AI Accounts.")
            )
        }

        if (config.apiKey.isNotBlank()) {
            return Result.success(ResolvedAuth(ResolvedAuthKind.API_KEY, config.apiKey.trim()))
        }
        val fallbackToken = oauthTokenProvider?.invoke(forceRefreshOAuth)
        if (!fallbackToken.isNullOrBlank()) {
            return Result.success(ResolvedAuth(ResolvedAuthKind.OAUTH_BEARER, fallbackToken))
        }
        return Result.failure(
            IllegalStateException("Gemini API key or Google Account sign-in is missing. Configure one in Settings -> AI Accounts.")
        )
    }

    private fun buildRequest(
        modelPath: String,
        auth: ResolvedAuth,
        payloadJson: JSONObject? = null
    ): Request {
        val base = config.baseUrl.trimEnd('/')
        val url = when (auth.kind) {
            ResolvedAuthKind.OAUTH_BEARER -> "$base/v1beta/models/$modelPath"
            ResolvedAuthKind.API_KEY -> "$base/v1beta/models/$modelPath?key=${auth.credential}"
        }
        val builder = Request.Builder().url(url)
        when (auth.kind) {
            ResolvedAuthKind.OAUTH_BEARER -> builder.addHeader("Authorization", "Bearer ${auth.credential}")
            ResolvedAuthKind.API_KEY -> builder.addHeader("x-goog-api-key", auth.credential)
        }
        if (payloadJson != null) {
            builder.post(payloadJson.toString().toRequestBody("application/json".toMediaType()))
        } else {
            builder.get()
        }
        return builder.build()
    }

    /**
     * Executes a Gemini HTTP call with automatic OAuth token refresh on 401
     * and fallback to `gemini-flash-lite-latest` on 404.
     */
    private suspend fun executeGeminiCall(
        suffix: String,
        payloadJson: JSONObject? = null
    ): Result<Pair<String, String>> {
        var auth = resolveAuth(false).getOrElse { return Result.failure(it) }
        var targetModel = config.model
        var request = buildRequest("$targetModel$suffix", auth, payloadJson)
        var response = client.newCall(request).execute()
        var body = response.body?.string() ?: ""

        // Refresh expired Google OAuth token once on 401
        if (!response.isSuccessful && response.code == 401 && auth.kind == ResolvedAuthKind.OAUTH_BEARER) {
            response.close()
            val refreshed = resolveAuth(true).getOrNull()
            if (refreshed != null && refreshed.credential != auth.credential) {
                auth = refreshed
                request = buildRequest("$targetModel$suffix", auth, payloadJson)
                response = client.newCall(request).execute()
                body = response.body?.string() ?: ""
            }
        }

        // Automatic fallback for deprecated or unavailable models
        if (!response.isSuccessful && response.code == 404 && targetModel != "gemini-flash-lite-latest") {
            response.close()
            targetModel = "gemini-flash-lite-latest"
            request = buildRequest("$targetModel$suffix", auth, payloadJson)
            response = client.newCall(request).execute()
            body = response.body?.string() ?: ""
        }

        response.use { resp ->
            if (!resp.isSuccessful) {
                return Result.failure(parseHttpError(resp.code, body, "Google Gemini"))
            }
            return Result.success(targetModel to body)
        }
    }

    override suspend fun generateReplies(params: GenerateRepliesParams): Result<ReplyGenerationResponse> =
        withContext(Dispatchers.IO) {
            try {
                val systemPrompt = PromptBuilder.buildSystemInstruction(params.styleOptions, params.customPreset)
                val userContent = PromptBuilder.buildUserMessage(params.conversationContext)

                val partsArray = org.json.JSONArray().put(JSONObject().put("text", userContent))
                val imageBase64 = params.conversationContext.screenshotBase64
                if (!imageBase64.isNullOrBlank()) {
                    partsArray.put(JSONObject().apply {
                        put("inlineData", JSONObject().apply {
                            put("mimeType", "image/jpeg")
                            put("data", imageBase64)
                        })
                    })
                }

                val requestJson = JSONObject().apply {
                    put("system_instruction", JSONObject().apply {
                        put("parts", org.json.JSONArray().put(JSONObject().put("text", systemPrompt)))
                    })
                    put("contents", org.json.JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", partsArray)
                        }
                    ))
                    put("generationConfig", JSONObject().apply {
                        put("responseMimeType", "application/json")
                        put("temperature", 0.75)
                    })
                }

                val callResult = executeGeminiCall(":generateContent", requestJson)
                callResult.map { (_, body) ->
                    parseGeminiResponse(body, params.styleOptions.selectedStyle)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    override suspend fun refineReply(params: RefineReplyParams): Result<ReplyGenerationResponse> =
        withContext(Dispatchers.IO) {
            try {
                val prompt = PromptBuilder.buildRefinementPrompt(
                    originalReply = params.originalReply,
                    refinementType = params.refinementType,
                    targetMessage = params.conversationContext.resolvedTargetText,
                    context = params.conversationContext
                )

                val requestJson = JSONObject().apply {
                    put("contents", org.json.JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", org.json.JSONArray().put(JSONObject().put("text", prompt)))
                        }
                    ))
                    put("generationConfig", JSONObject().apply {
                        put("responseMimeType", "application/json")
                        put("temperature", 0.7)
                    })
                }

                val callResult = executeGeminiCall(":generateContent", requestJson)
                callResult.map { (_, body) ->
                    parseGeminiResponse(body, ReplyStyle.CASUAL)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    override suspend fun generateConversationStarters(params: GenerateStartersParams): Result<List<ConversationStarter>> =
        withContext(Dispatchers.IO) {
            try {
                val systemPrompt = PromptBuilder.buildStartersSystemInstruction(params.category, params.language)
                val userContent = PromptBuilder.buildStartersUserMessage(params.category, params.profileOrTopic)

                val requestJson = JSONObject().apply {
                    put("system_instruction", JSONObject().apply {
                        put("parts", org.json.JSONArray().put(JSONObject().put("text", systemPrompt)))
                    })
                    put("contents", org.json.JSONArray().put(
                        JSONObject().apply {
                            put("role", "user")
                            put("parts", org.json.JSONArray().put(JSONObject().put("text", userContent)))
                        }
                    ))
                    put("generationConfig", JSONObject().apply {
                        put("responseMimeType", "application/json")
                        put("temperature", 0.85)
                    })
                }

                val callResult = executeGeminiCall(":generateContent", requestJson)
                callResult.map { (_, body) ->
                    val root = JSONObject(body)
                    val candidates = root.optJSONArray("candidates")
                    val rawText = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optString("text") ?: ""
                    StartersJsonParser.parse(rawText, params.category)
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    override suspend fun testConnection(): ProviderTestResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        try {
            val callResult = executeGeminiCall("", null)
            val elapsed = System.currentTimeMillis() - startTime
            callResult.fold(
                onSuccess = { (targetModel, _) ->
                    ProviderTestResult(
                        isSuccess = true,
                        responseTimeMs = elapsed,
                        message = "Connected successfully to $targetModel (${elapsed}ms)",
                        availableModels = listOf(
                            "gemini-flash-lite-latest",
                            "gemini-flash-latest",
                            "gemini-pro-latest",
                            "gemini-3.1-flash-lite",
                            "gemini-2.5-pro",
                            "gemini-2.5-flash"
                        )
                    )
                },
                onFailure = { ex ->
                    ProviderTestResult(
                        isSuccess = false,
                        responseTimeMs = elapsed,
                        message = ex.message ?: "Connection failed"
                    )
                }
            )
        } catch (e: Exception) {
            ProviderTestResult(false, 0, e.localizedMessage ?: "Network error connecting to Gemini")
        }
    }

    private fun parseGeminiResponse(rawJson: String, defaultStyle: ReplyStyle): ReplyGenerationResponse {
        val root = JSONObject(rawJson)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            throw IllegalStateException("Gemini returned no candidates.")
        }

        val firstCandidate = candidates.getJSONObject(0)
        val content = firstCandidate.getJSONObject("content")
        val parts = content.getJSONArray("parts")
        val rawText = parts.getJSONObject(0).getString("text")

        // Parse structured output
        return parseReplyJson(rawText, defaultStyle)
    }

    private fun parseReplyJson(rawText: String, defaultStyle: ReplyStyle): ReplyGenerationResponse {
        // Find JSON payload if surrounded by markdown fences
        val cleaned = rawText.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val json = JSONObject(cleaned)
        val targetMessage = json.optString("target_message", "")
        val detectedLanguage = json.optString("detected_language", "English")
        val summary = json.optString("conversation_summary", "")

        val suggestionsArray = json.optJSONArray("suggestions")
        val suggestionsList = mutableListOf<ReplySuggestion>()

        if (suggestionsArray != null) {
            for (i in 0 until suggestionsArray.length()) {
                val item = suggestionsArray.getJSONObject(i)
                val text = item.optString("text", "").trim()
                if (text.isNotBlank()) {
                    val styleTitle = item.optString("style", defaultStyle.title)
                    val style = ReplyStyle.values().firstOrNull { it.title.equals(styleTitle, ignoreCase = true) }
                        ?: defaultStyle
                    val description = item.optString("description", "")
                    suggestionsList.add(
                        ReplySuggestion(
                            text = text,
                            style = style,
                            description = description,
                            detectedLanguage = detectedLanguage
                        )
                    )
                }
            }
        }

        return ReplyGenerationResponse(
            targetMessage = targetMessage,
            detectedLanguage = detectedLanguage,
            conversationSummary = summary,
            suggestions = suggestionsList
        )
    }

    private fun parseHttpError(code: Int, body: String, provider: String): Exception {
        return try {
            val json = JSONObject(body)
            val error = json.optJSONObject("error")
            val message = error?.optString("message") ?: body
            when (code) {
                400 -> IllegalArgumentException("$provider request error: $message")
                401, 403 -> SecurityException("$provider authentication failed. Check your API key.")
                429 -> IllegalStateException("$provider quota exceeded or rate limit reached.")
                else -> RuntimeException("$provider error ($code): $message")
            }
        } catch (_: Exception) {
            RuntimeException("$provider returned HTTP $code: $body")
        }
    }
}
