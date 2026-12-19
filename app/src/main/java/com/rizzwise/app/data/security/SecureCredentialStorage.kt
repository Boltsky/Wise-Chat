package com.rizzwise.app.data.security

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONObject

data class GoogleOAuthTokens(
    val accessToken: String,
    val refreshToken: String = "",
    val expiresAtMs: Long = 0L,
    val accountEmail: String? = null,
    val clientId: String = ""
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis(), bufferMs: Long = 60_000L): Boolean {
        if (expiresAtMs <= 0L) return false
        return nowMs >= (expiresAtMs - bufferMs)
    }
}

class SecureCredentialStorage(context: Context) {

    private val sharedPreferences: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            EncryptedSharedPreferences.create(
                context,
                "wise_chat_secure_creds",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Fallback for emulators/environments with broken Keystore provider
            context.getSharedPreferences("wise_chat_creds_fallback", Context.MODE_PRIVATE)
        }
    }

    fun saveApiKey(providerId: String, apiKey: String) {
        sharedPreferences.edit().putString("key_$providerId", apiKey.trim()).apply()
    }

    fun getApiKey(providerId: String): String {
        return sharedPreferences.getString("key_$providerId", "") ?: ""
    }

    fun removeApiKey(providerId: String) {
        sharedPreferences.edit().remove("key_$providerId").apply()
    }

    fun saveGoogleOAuthTokens(providerId: String, tokens: GoogleOAuthTokens) {
        val json = JSONObject().apply {
            put("accessToken", tokens.accessToken)
            put("refreshToken", tokens.refreshToken)
            put("expiresAtMs", tokens.expiresAtMs)
            put("accountEmail", tokens.accountEmail ?: "")
            put("clientId", tokens.clientId)
        }.toString()
        sharedPreferences.edit().putString("oauth_$providerId", json).apply()
    }

    fun getGoogleOAuthTokens(providerId: String): GoogleOAuthTokens? {
        val raw = sharedPreferences.getString("oauth_$providerId", null) ?: return null
        return try {
            val json = JSONObject(raw)
            val accessToken = json.optString("accessToken", "")
            if (accessToken.isBlank()) return null
            GoogleOAuthTokens(
                accessToken = accessToken,
                refreshToken = json.optString("refreshToken", ""),
                expiresAtMs = json.optLong("expiresAtMs", 0L),
                accountEmail = json.optString("accountEmail", "").ifBlank { null },
                clientId = json.optString("clientId", "")
            )
        } catch (_: Exception) {
            null
        }
    }

    fun clearGoogleOAuthTokens(providerId: String) {
        sharedPreferences.edit().remove("oauth_$providerId").apply()
    }

    fun saveOAuthClientId(clientId: String) {
        sharedPreferences.edit().putString("google_oauth_client_id", clientId.trim()).apply()
    }

    fun getOAuthClientId(): String {
        return sharedPreferences.getString("google_oauth_client_id", "") ?: ""
    }

    fun clearAllKeys() {
        sharedPreferences.edit().clear().apply()
    }
}
