package com.sycamorecreek.sonoswidget.sonos.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class TokenStoreTest {

    private class InMemoryBlobStore(var value: String? = null) : TokenBlobStore {
        override fun read(): String? = value
        override fun write(value: String?) {
            this.value = value
        }
    }

    /** Real JVM AES-256-GCM cipher mirroring [AndroidKeystoreTokenCipher]'s wire format. */
    private class JvmAesGcmCipher(
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    ) : TokenCipher {
        private val random = SecureRandom()

        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val encrypted = cipher.doFinal(plaintext)
            return ByteArray(1 + 12 + encrypted.size).apply {
                this[0] = 1
                System.arraycopy(iv, 0, this, 1, 12)
                System.arraycopy(encrypted, 0, this, 13, encrypted.size)
            }
        }

        override fun decrypt(payload: ByteArray): ByteArray? {
            if (payload.size < 29 || payload[0] != 1.toByte()) return null
            return try {
                val iv = payload.copyOfRange(1, 13)
                val ciphertext = payload.copyOfRange(13, payload.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.doFinal(ciphertext)
            } catch (_: Exception) {
                null
            }
        }
    }

    @Test
    fun `tokens encrypt at rest without plaintext leakage and reload cleanly`() {
        var now = 1_000_000L
        val blob = InMemoryBlobStore()
        val cipher = JvmAesGcmCipher()

        val store1 = TokenStore(blob, cipher) { now }
        store1.saveTokens("access-secret-123", "refresh-secret-456", expiresInSeconds = 3600)
        store1.pendingOAuthState = "csrf-state-789"

        val persisted = blob.value
        assertNotNull(persisted)
        assertFalse(persisted!!.contains("access-secret-123"))
        assertFalse(persisted.contains("refresh-secret-456"))
        assertFalse(persisted.contains("csrf-state-789"))

        // Reload in a fresh TokenStore instance with the same key and backing blob.
        val store2 = TokenStore(blob, cipher) { now }
        assertTrue(store2.isLoggedIn)
        assertEquals("access-secret-123", store2.accessToken)
        assertEquals("refresh-secret-456", store2.refreshToken)
        assertEquals("csrf-state-789", store2.pendingOAuthState)
        assertFalse(store2.isAccessTokenExpired)

        // Expiry triggers inside the 60-second safety buffer before actual expiry.
        now += (3600L * 1000L) - TokenStore.EXPIRY_BUFFER_MS
        assertTrue(store2.isAccessTokenExpired)
    }

    @Test
    fun `updateAccessToken preserves or rotates refresh token and clearTokens wipes storage`() {
        val now = 5_000_000L
        val blob = InMemoryBlobStore()
        val cipher = JvmAesGcmCipher()
        val store = TokenStore(blob, cipher) { now }

        store.saveTokens("a1", "r1", expiresInSeconds = 600)
        store.updateAccessToken("a2", expiresInSeconds = 1200)
        assertEquals("a2", store.accessToken)
        assertEquals("r1", store.refreshToken)

        store.updateAccessToken("a3", expiresInSeconds = 1200, newRefreshToken = "r2")
        assertEquals("a3", store.accessToken)
        assertEquals("r2", store.refreshToken)

        store.clearTokens()
        assertFalse(store.isLoggedIn)
        assertNull(store.accessToken)
        assertNull(store.refreshToken)
        assertNull(blob.value)
    }

    @Test
    fun `tampered ciphertext or wrong keystore key discards unreadable blob cleanly`() {
        val blob = InMemoryBlobStore()
        val originalCipher = JvmAesGcmCipher()
        val store = TokenStore(blob, originalCipher)
        store.saveTokens("a1", "r1", expiresInSeconds = 3600)
        assertNotNull(blob.value)

        // Different key simulates a restored backup / invalidated Keystore key.
        val wrongKeyStore = TokenStore(blob, JvmAesGcmCipher())
        assertFalse(wrongKeyStore.isLoggedIn)
        assertNull(wrongKeyStore.accessToken)
        assertNull(blob.value)
    }

    @Test
    fun `cipher failure never falls back to plaintext persistence`() {
        val blob = InMemoryBlobStore()
        val failingCipher = object : TokenCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray? = null
            override fun decrypt(payload: ByteArray): ByteArray? = null
        }

        val store = TokenStore(blob, failingCipher)
        store.saveTokens("secret-access", "secret-refresh", expiresInSeconds = 3600)

        assertNull(blob.value)
        assertFalse(store.isLoggedIn)
    }
}
