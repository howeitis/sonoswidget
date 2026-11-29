package com.sycamorecreek.sonoswidget.sonos.cloud

import android.content.Context
import android.util.Log
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import com.sycamorecreek.sonoswidget.sonos.awaitResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import com.sycamorecreek.sonoswidget.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Manages the Sonos OAuth 2.0 Authorization Code flow.
 *
 * Flow:
 * 1. [launchLogin] opens a Custom Tab to the Sonos authorization endpoint
 * 2. User signs in and grants access
 * 3. Sonos redirects to https://sycamorecreekconsulting.com/callback?code=...&state=...
 * 4. [handleCallback] exchanges the authorization code for tokens via the
 *    site's token proxy, which holds the client secret (see [TOKEN_URL])
 * 5. Tokens are stored securely in [TokenStore]
 *
 * Token refresh is handled automatically by [ensureValidToken].
 */
class SonosOAuthManager(
    private val tokenStore: OAuthTokenStorage,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build(),
    private val tokenUrl: String = TOKEN_URL
) {

    /** Serializes token refreshes so rotating refresh tokens cannot race and revoke each other. */
    private val refreshMutex = Mutex()

    companion object {
        private const val TAG = "SonosOAuthManager"

        // Sonos OAuth endpoints
        private const val AUTH_BASE = "https://api.sonos.com/login/v3/oauth"

        // Token exchange and refresh go through a server-side proxy
        // (sycamore-creek repo, api/sonos/token.js) that adds the client
        // secret. A secret compiled into the APK could be extracted by anyone
        // holding the APK, so the app ships only the public client id.
        private const val TOKEN_URL = "https://sycamorecreekconsulting.com/api/sonos/token"

        // Public client id (local.properties via BuildConfig); used in the login URL.
        val CLIENT_ID = BuildConfig.SONOS_CLIENT_ID

        const val REDIRECT_URI = "https://sycamorecreekconsulting.com/callback"
        private const val SCOPE = "playback-control-all"
    }

    /**
     * Opens a Custom Tab to the Sonos login page.
     * Generates a random state parameter for CSRF protection.
     *
     * @return The state parameter used, so the callback can verify it.
     */
    fun launchLogin(context: Context): String {
        val state = java.util.UUID.randomUUID().toString()
        // Persist so the CSRF check still works if the OS kills the activity
        // while the Custom Tab is in the foreground (the common real-world path).
        tokenStore.pendingOAuthState = state

        val authUrl = AUTH_BASE.toUri().buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("state", state)
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .build()

        Log.d(TAG, "Launching Sonos OAuth Custom Tab")

        val customTabsIntent = CustomTabsIntent.Builder().build()
        customTabsIntent.launchUrl(context, authUrl)

        return state
    }

    /**
     * Exchanges an authorization code for access and refresh tokens.
     *
     * Called when the app receives the https://sycamorecreekconsulting.com/callback redirect.
     *
     * @param code  The authorization code from the callback URI
     * @return true if tokens were obtained and stored successfully
     */
    suspend fun handleCallback(code: String): Boolean = withContext(Dispatchers.IO) {
        Log.d(TAG, "Exchanging authorization code for tokens")

        val formBody = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .build()

        val request = Request.Builder()
            .url(tokenUrl)
            .addHeader("Content-Type", "application/x-www-form-urlencoded")
            .post(formBody)
            .build()

        try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Token exchange failed: HTTP ${response.code} — ${response.body?.string()}")
                    return@withContext false
                }

                val body = response.body?.string() ?: return@withContext false
                val json = JSONObject(body)

                val accessToken = json.getString("access_token")
                val refreshToken = json.getString("refresh_token")
                val expiresIn = json.getLong("expires_in")

                tokenStore.saveTokens(accessToken, refreshToken, expiresIn)
                Log.d(TAG, "OAuth tokens obtained successfully")
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.e(TAG, "Token exchange network error", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Token exchange parse error", e)
            false
        }
    }

    /**
     * Refreshes the access token using the stored refresh token.
     *
     * @return true if the token was refreshed successfully
     */
    suspend fun refreshAccessToken(): Boolean = refreshMutex.withLock {
        refreshAccessTokenLocked()
    }

    private suspend fun refreshAccessTokenLocked(): Boolean = withContext(Dispatchers.IO) {
        val refreshToken = tokenStore.refreshToken
        if (refreshToken == null) {
            Log.w(TAG, "No refresh token available")
            return@withContext false
        }

        Log.d(TAG, "Refreshing access token")

        val formBody = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()

        val request = Request.Builder()
            .url(tokenUrl)
            .addHeader("Content-Type", "application/x-www-form-urlencoded")
            .post(formBody)
            .build()

        try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Token refresh failed: HTTP ${response.code} — ${response.body?.string()}")
                    if (response.code == 401) {
                        Log.w(TAG, "Refresh token revoked, clearing tokens")
                        tokenStore.clearTokens()
                    }
                    return@withContext false
                }

                val body = response.body?.string() ?: return@withContext false
                val json = JSONObject(body)

                val newAccessToken = json.getString("access_token")
                val expiresIn = json.getLong("expires_in")
                val newRefreshToken: String? = if (json.has("refresh_token")) json.getString("refresh_token") else null

                tokenStore.updateAccessToken(newAccessToken, expiresIn, newRefreshToken)
                Log.d(TAG, "Access token refreshed successfully")
                true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Log.e(TAG, "Token refresh network error", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Token refresh parse error", e)
            false
        }
    }

    /**
     * Ensures a valid access token is available, refreshing if needed.
     * Serializes refreshes so concurrent callers coalesce onto one request.
     *
     * @return A valid access token, or null if login is required
     */
    suspend fun ensureValidToken(): String? {
        if (!tokenStore.isLoggedIn) return null
        if (!tokenStore.isAccessTokenExpired) {
            tokenStore.accessToken?.let { return it }
        }

        return refreshMutex.withLock {
            if (!tokenStore.isLoggedIn) return@withLock null
            if (!tokenStore.isAccessTokenExpired) {
                tokenStore.accessToken?.let { return@withLock it }
            }
            if (!refreshAccessTokenLocked()) return@withLock null
            tokenStore.accessToken
        }
    }

    /**
     * Forces a single refresh after an HTTP 401 for [failedAccessToken]. If
     * another caller already rotated past [failedAccessToken] while waiting for
     * the lock, reuses the fresh token instead of issuing a duplicate refresh.
     */
    suspend fun forceRefreshToken(failedAccessToken: String): String? {
        if (!tokenStore.isLoggedIn) return null

        return refreshMutex.withLock {
            if (!tokenStore.isLoggedIn) return@withLock null
            val current = tokenStore.accessToken
            if (current != null && current != failedAccessToken && !tokenStore.isAccessTokenExpired) {
                return@withLock current
            }
            if (!refreshAccessTokenLocked()) return@withLock null
            tokenStore.accessToken
        }
    }

    /**
     * Verifies the OAuth callback `state` against the value persisted at login
     * time, then clears it (single-use). Fails closed: a missing expected state
     * (e.g. an unsolicited callback) is treated as a verification failure.
     *
     * @return true only if a pending state existed and matches [received].
     */
    fun verifyAndConsumeState(received: String?): Boolean {
        val expected = tokenStore.pendingOAuthState
        tokenStore.pendingOAuthState = null
        return expected != null && expected == received
    }

    val isLoggedIn: Boolean
        get() = tokenStore.isLoggedIn

    fun logout() {
        tokenStore.clearTokens()
        Log.d(TAG, "User logged out")
    }
}
