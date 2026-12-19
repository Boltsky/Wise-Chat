package com.rizzwise.app.engine.auth

import com.rizzwise.app.data.security.GoogleOAuthTokens
import com.rizzwise.app.domain.model.AiProviderConfig
import com.rizzwise.app.domain.model.AuthMode
import com.rizzwise.app.domain.model.ConversationContext
import com.rizzwise.app.domain.model.ChatMessage
import com.rizzwise.app.domain.model.ProviderType
import com.rizzwise.app.domain.model.SenderRole
import com.rizzwise.app.domain.model.StyleCustomization
import com.rizzwise.app.engine.provider.GenerateRepliesParams
import com.rizzwise.app.engine.provider.GeminiProvider
import com.rizzwise.app.engine.provider.ProviderCoordinator
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class GoogleAuthAndFailoverTest {

    @Test
    fun `test GoogleOAuthTokens expiry check respects safety buffer`() {
        val now = 1_000_000L
        val validToken = GoogleOAuthTokens(accessToken = "tok", expiresAtMs = now + 120_000L)
        assertFalse(validToken.isExpired(nowMs = now, bufferMs = 60_000L))

        val expiringSoonToken = GoogleOAuthTokens(accessToken = "tok", expiresAtMs = now + 30_000L)
        assertTrue(expiringSoonToken.isExpired(nowMs = now, bufferMs = 60_000L))

        val noExpiryToken = GoogleOAuthTokens(accessToken = "tok", expiresAtMs = 0L)
        assertFalse(noExpiryToken.isExpired(nowMs = now))
    }

    @Test
    fun `test GeminiProvider uses Bearer token header in GOOGLE_OAUTH mode`() = runTest {
        var capturedAuthHeader: String? = null
        var capturedUrl: String? = null

        val mockInterceptor = Interceptor { chain ->
            val req = chain.request()
            capturedAuthHeader = req.header("Authorization")
            capturedUrl = req.url.toString()
            val bodyJson = """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          {
                            "text": "{\"target_message\":\"Hey\",\"detected_language\":\"English\",\"suggestions\":[{\"text\":\"Hey there!\",\"style\":\"Casual\",\"description\":\"Friendly\"}]}"
                          }
                        ]
                      }
                    }
                  ]
                }
            """.trimIndent()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bodyJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val client = OkHttpClient.Builder().addInterceptor(mockInterceptor).build()
        val config = AiProviderConfig(
            id = "default-gemini",
            type = ProviderType.GEMINI,
            authMode = AuthMode.GOOGLE_OAUTH,
            hasGoogleOAuth = true,
            apiKey = ""
        )
        val provider = GeminiProvider(
            config = config,
            client = client,
            oauthTokenProvider = { "ya29.test-oauth-token" }
        )

        val ctx = ConversationContext(
            messages = listOf(ChatMessage(text = "Hey", sender = SenderRole.INCOMING, isTarget = true))
        )
        val result = provider.generateReplies(
            GenerateRepliesParams(conversationContext = ctx, styleOptions = StyleCustomization())
        )

        assertTrue(result.isSuccess)
        assertEquals("Bearer ya29.test-oauth-token", capturedAuthHeader)
        assertFalse(capturedUrl!!.contains("?key="))
        assertEquals("Hey there!", result.getOrNull()?.suggestions?.firstOrNull()?.text)
    }

    @Test
    fun `test ProviderCoordinator alternate credential selection and quota error detection`() {
        val byokWithOAuth = AiProviderConfig(
            type = ProviderType.GEMINI,
            authMode = AuthMode.BYOK,
            apiKey = "AIzaTestKey",
            hasGoogleOAuth = true
        )
        val altOAuth = ProviderCoordinator.buildAlternateCredentialConfig(byokWithOAuth)
        assertEquals(AuthMode.GOOGLE_OAUTH, altOAuth?.authMode)

        val oauthWithByok = AiProviderConfig(
            type = ProviderType.GEMINI,
            authMode = AuthMode.GOOGLE_OAUTH,
            apiKey = "AIzaTestKey",
            hasGoogleOAuth = true
        )
        val altByok = ProviderCoordinator.buildAlternateCredentialConfig(oauthWithByok)
        assertEquals(AuthMode.BYOK, altByok?.authMode)

        val oauthOnly = AiProviderConfig(
            type = ProviderType.GEMINI,
            authMode = AuthMode.GOOGLE_OAUTH,
            apiKey = "",
            hasGoogleOAuth = true
        )
        assertNull(ProviderCoordinator.buildAlternateCredentialConfig(oauthOnly))

        assertTrue(ProviderCoordinator.isQuotaOrAuthError(IllegalStateException("Google Gemini quota exceeded or rate limit reached.")))
        assertTrue(ProviderCoordinator.isQuotaOrAuthError(RuntimeException("HTTP 429 RESOURCE_EXHAUSTED")))
        assertFalse(ProviderCoordinator.isQuotaOrAuthError(RuntimeException("Socket timeout")))
    }
}
