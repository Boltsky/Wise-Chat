package com.rizzwise.app.engine.auth

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.rizzwise.app.BuildConfig
import com.rizzwise.app.data.security.GoogleOAuthTokens
import com.rizzwise.app.data.security.SecureCredentialStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

sealed class NativeAuthStep {
    data class Success(val tokens: GoogleOAuthTokens) : NativeAuthStep()
    data class NeedsResolution(val pendingIntent: PendingIntent) : NativeAuthStep()
    data class NeedsBrowserFallback(val reason: String, val hasConfiguredClientId: Boolean) : NativeAuthStep()
    data class Error(val message: String) : NativeAuthStep()
}

data class PendingPkceSession(
    val providerId: String,
    val clientId: String,
    val codeVerifier: String,
    val state: String
)

class GoogleAuthManager(
    private val context: Context,
    private val secureStorage: SecureCredentialStorage,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
) {
    private var pendingPkceSession: PendingPkceSession? = null

    private val _oauthEvents = MutableSharedFlow<Result<Pair<String, GoogleOAuthTokens>>>(extraBufferCapacity = 4)
    val oauthEvents: SharedFlow<Result<Pair<String, GoogleOAuthTokens>>> = _oauthEvents.asSharedFlow()

    fun getConfiguredClientId(): String {
        return secureStorage.getOAuthClientId().ifBlank { BuildConfig.GOOGLE_OAUTH_CLIENT_ID }
    }

    fun saveClientId(clientId: String) {
        secureStorage.saveOAuthClientId(clientId)
    }

    /**
     * Step 1A: Native Android Google Account authorization via Play Services AuthorizationClient.
     */
    suspend fun requestNativeAuthorization(providerId: String): NativeAuthStep = withContext(Dispatchers.Main) {
        try {
            val authRequest = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(GEMINI_SCOPE), Scope(EMAIL_SCOPE)))
                .build()

            val result = suspendCancellableCoroutine<Result<AuthorizationResult>> { cont ->
                Identity.getAuthorizationClient(context)
                    .authorize(authRequest)
                    .addOnSuccessListener { authResult ->
                        if (cont.isActive) cont.resume(Result.success(authResult))
                    }
                    .addOnFailureListener { ex ->
                        if (cont.isActive) cont.resume(Result.failure(ex))
                    }
            }

            result.fold(
                onSuccess = { authResult ->
                    val pendingIntent = authResult.pendingIntent
                    if (authResult.hasResolution() && pendingIntent != null) {
                        NativeAuthStep.NeedsResolution(pendingIntent)
                    } else {
                        val accessToken = authResult.accessToken
                        if (accessToken.isNullOrBlank()) {
                            NativeAuthStep.Error("Google did not return an access token.")
                        } else {
                            val email = withContext(Dispatchers.IO) { fetchUserEmail(accessToken) }
                            val tokens = GoogleOAuthTokens(
                                accessToken = accessToken,
                                expiresAtMs = System.currentTimeMillis() + 55 * 60_000L,
                                accountEmail = email
                            )
                            secureStorage.saveGoogleOAuthTokens(providerId, tokens)
                            NativeAuthStep.Success(tokens)
                        }
                    }
                },
                onFailure = { ex ->
                    Log.w(TAG, "Native Google Auth failed: ${ex.message}", ex)
                    val rawMsg = ex.message.orEmpty()
                    val isUnregistered = rawMsg.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) ||
                        rawMsg.contains("DEVELOPER_ERROR", ignoreCase = true) ||
                        rawMsg.contains("10:") ||
                        rawMsg.contains("8:")
                    if (isUnregistered) {
                        NativeAuthStep.NeedsBrowserFallback(
                            reason = "1-tap Google Sign-In requires a registered OAuth Client ID. Enter your OAuth Client ID below to sign in via browser, or use a Gemini API key.",
                            hasConfiguredClientId = getConfiguredClientId().isNotBlank()
                        )
                    } else {
                        NativeAuthStep.Error(
                            ex.localizedMessage ?: "Google Sign-In unavailable. Try Browser OAuth or a Gemini API key."
                        )
                    }
                }
            )
        } catch (e: Exception) {
            NativeAuthStep.Error(e.localizedMessage ?: "Failed to launch Google Sign-In.")
        }
    }

    suspend fun handleNativeAuthorizationIntent(
        providerId: String,
        intent: Intent?
    ): Result<GoogleOAuthTokens> = withContext(Dispatchers.IO) {
        try {
            if (intent == null) {
                return@withContext Result.failure(IllegalStateException("Google Sign-In was cancelled."))
            }
            val authResult = Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(intent)
            val accessToken = authResult.accessToken
            if (accessToken.isNullOrBlank()) {
                return@withContext Result.failure(IllegalStateException("Google Sign-In succeeded but returned no access token."))
            }
            val email = fetchUserEmail(accessToken)
            val tokens = GoogleOAuthTokens(
                accessToken = accessToken,
                expiresAtMs = System.currentTimeMillis() + 55 * 60_000L,
                accountEmail = email
            )
            secureStorage.saveGoogleOAuthTokens(providerId, tokens)
            Result.success(tokens)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Step 1B: OAuth 2.0 PKCE Browser Sign-In (works with any Google Cloud Android/Desktop OAuth Client ID).
     */
    fun launchBrowserOAuth(
        activityContext: Context,
        providerId: String,
        clientIdInput: String
    ): Result<Unit> {
        val clientId = clientIdInput.trim().ifBlank { getConfiguredClientId() }
        if (clientId.isBlank()) {
            return Result.failure(
                IllegalArgumentException("Please enter your Google Cloud OAuth Client ID first.")
            )
        }
        saveClientId(clientId)

        val codeVerifier = generateRandomUrlSafe(48)
        val codeChallenge = sha256Base64Url(codeVerifier)
        val state = generateRandomUrlSafe(24)

        pendingPkceSession = PendingPkceSession(
            providerId = providerId,
            clientId = clientId,
            codeVerifier = codeVerifier,
            state = state
        )

        val authUri = Uri.parse(GOOGLE_AUTH_URL).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", "$GEMINI_SCOPE $EMAIL_SCOPE")
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("state", state)
            .build()

        return try {
            val customTabsIntent = CustomTabsIntent.Builder().build()
            customTabsIntent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            customTabsIntent.launchUrl(activityContext, authUri)
            Result.success(Unit)
        } catch (_: Exception) {
            try {
                val browserIntent = Intent(Intent.ACTION_VIEW, authUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activityContext.startActivity(browserIntent)
                Result.success(Unit)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
    }

    suspend fun handleOAuthRedirect(uri: Uri): Result<Pair<String, GoogleOAuthTokens>> = withContext(Dispatchers.IO) {
        val session = pendingPkceSession
            ?: return@withContext Result.failure<Pair<String, GoogleOAuthTokens>>(
                IllegalStateException("No active Google Sign-In session.")
            ).also { _oauthEvents.tryEmit(it) }

        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            pendingPkceSession = null
            val res = Result.failure<Pair<String, GoogleOAuthTokens>>(
                SecurityException("Google Sign-In denied: $error")
            )
            _oauthEvents.tryEmit(res)
            return@withContext res
        }

        val returnedState = uri.getQueryParameter("state")
        if (returnedState != session.state) {
            pendingPkceSession = null
            val res = Result.failure<Pair<String, GoogleOAuthTokens>>(
                SecurityException("OAuth state mismatch. Please try again.")
            )
            _oauthEvents.tryEmit(res)
            return@withContext res
        }

        val code = uri.getQueryParameter("code")
        if (code.isNullOrBlank()) {
            pendingPkceSession = null
            val res = Result.failure<Pair<String, GoogleOAuthTokens>>(
                IllegalStateException("Authorization code missing in Google redirect.")
            )
            _oauthEvents.tryEmit(res)
            return@withContext res
        }

        pendingPkceSession = null
        val exchanged = exchangeAuthCodeForTokens(session, code)
        val finalResult = exchanged.map { tokens -> session.providerId to tokens }
        _oauthEvents.tryEmit(finalResult)
        finalResult
    }

    private fun exchangeAuthCodeForTokens(
        session: PendingPkceSession,
        code: String
    ): Result<GoogleOAuthTokens> {
        return try {
            val formBody = FormBody.Builder()
                .add("client_id", session.clientId)
                .add("code", code)
                .add("code_verifier", session.codeVerifier)
                .add("redirect_uri", REDIRECT_URI)
                .add("grant_type", "authorization_code")
                .build()

            val request = Request.Builder()
                .url(GOOGLE_TOKEN_URL)
                .post(formBody)
                .build()

            client.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return Result.failure(RuntimeException("Token exchange failed (${response.code}): $body"))
                }
                val json = JSONObject(body)
                val accessToken = json.optString("access_token", "")
                if (accessToken.isBlank()) {
                    return Result.failure(IllegalStateException("Google token response missing access_token"))
                }
                val refreshToken = json.optString("refresh_token", "")
                val expiresInSec = json.optLong("expires_in", 3600L)
                val expiresAtMs = System.currentTimeMillis() + (expiresInSec * 1000L)
                val email = fetchUserEmail(accessToken)

                val tokens = GoogleOAuthTokens(
                    accessToken = accessToken,
                    refreshToken = refreshToken,
                    expiresAtMs = expiresAtMs,
                    accountEmail = email,
                    clientId = session.clientId
                )
                secureStorage.saveGoogleOAuthTokens(session.providerId, tokens)
                Result.success(tokens)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Returns a valid access token for the provider, refreshing silently if expired.
     */
    suspend fun getValidAccessToken(
        providerId: String,
        forceRefresh: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        val tokens = secureStorage.getGoogleOAuthTokens(providerId) ?: return@withContext null
        if (!forceRefresh && !tokens.isExpired()) {
            return@withContext tokens.accessToken
        }

        // Try refresh_token first (from PKCE browser sign-in)
        if (tokens.refreshToken.isNotBlank() && tokens.clientId.isNotBlank()) {
            val refreshed = refreshAccessToken(providerId, tokens)
            if (refreshed != null) return@withContext refreshed.accessToken
        }

        // Fallback: silent Play Services AuthorizationClient re-auth
        try {
            val authRequest = AuthorizationRequest.builder()
                .setRequestedScopes(listOf(Scope(GEMINI_SCOPE), Scope(EMAIL_SCOPE)))
                .build()
            val result = suspendCancellableCoroutine<AuthorizationResult?> { cont ->
                Identity.getAuthorizationClient(context)
                    .authorize(authRequest)
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resume(null) }
            }
            val newToken = result?.accessToken
            if (!newToken.isNullOrBlank() && !result.hasResolution()) {
                val updated = tokens.copy(
                    accessToken = newToken,
                    expiresAtMs = System.currentTimeMillis() + 55 * 60_000L
                )
                secureStorage.saveGoogleOAuthTokens(providerId, updated)
                return@withContext newToken
            }
        } catch (_: Exception) {}

        if (!forceRefresh) tokens.accessToken else null
    }

    private fun refreshAccessToken(
        providerId: String,
        existing: GoogleOAuthTokens
    ): GoogleOAuthTokens? {
        return try {
            val formBody = FormBody.Builder()
                .add("client_id", existing.clientId)
                .add("refresh_token", existing.refreshToken)
                .add("grant_type", "refresh_token")
                .build()

            val request = Request.Builder()
                .url(GOOGLE_TOKEN_URL)
                .post(formBody)
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = JSONObject(response.body?.string() ?: return null)
                val newAccess = json.optString("access_token", "")
                if (newAccess.isBlank()) return null
                val expiresInSec = json.optLong("expires_in", 3600L)
                val updated = existing.copy(
                    accessToken = newAccess,
                    expiresAtMs = System.currentTimeMillis() + (expiresInSec * 1000L)
                )
                secureStorage.saveGoogleOAuthTokens(providerId, updated)
                updated
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchUserEmail(accessToken: String): String? {
        return try {
            val req = Request.Builder()
                .url(USERINFO_URL)
                .addHeader("Authorization", "Bearer $accessToken")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string() ?: return null)
                json.optString("email", "").ifBlank { null }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun signOut(providerId: String) {
        secureStorage.clearGoogleOAuthTokens(providerId)
    }

    private fun generateRandomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun sha256Base64Url(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    companion object {
        private const val TAG = "GoogleAuthManager"
        const val GEMINI_SCOPE = "https://www.googleapis.com/auth/generative-language.retriever"
        const val EMAIL_SCOPE = "https://www.googleapis.com/auth/userinfo.email"
        const val REDIRECT_URI = "com.rizzwise.app:/oauth2redirect"
        private const val GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
        private const val GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token"
        private const val USERINFO_URL = "https://www.googleapis.com/oauth2/v2/userinfo"
    }
}
