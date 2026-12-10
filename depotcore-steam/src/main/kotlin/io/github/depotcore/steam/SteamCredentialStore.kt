package io.github.depotcore.steam

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Persisted Steam session credentials (never includes a plaintext password). */
data class SteamCredentials(
    val accountName: String,
    val steamId64: Long,
    val refreshToken: String,
    val guardData: String? = null,
    val cellId: Int = 0,
    val personaName: String? = null,
) {
    val displayName: String get() = personaName?.takeIf { it.isNotBlank() } ?: accountName
}

/** Abstraction over encrypted credential persistence so JVM callers & unit tests work without Android Keystore. */
interface CredentialVault {
    fun load(): SteamCredentials?
    fun save(credentials: SteamCredentials)
    fun updateCellId(cellId: Int)
    fun clear()
}

/**
 * Encrypts [SteamCredentials] at rest with a device-bound AES-256-GCM key in `AndroidKeyStore`.
 */
class AndroidKeystoreCredentialVault(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME,
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : CredentialVault {
    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
    private val lock = Any()

    override fun load(): SteamCredentials? = synchronized(lock) {
        val encoded = prefs.getString(KEY_PAYLOAD, null) ?: return null
        val ivB64 = prefs.getString(KEY_IV, null) ?: return null
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(Base64.decode(encoded, Base64.NO_WRAP))
            parseJson(String(plain, Charsets.UTF_8))
        } catch (e: Exception) {
            if (isPermanentVaultError(e)) {
                Log.w(TAG, "Credential vault permanently invalidated/corrupted; clearing (${e.javaClass.simpleName})")
                clear()
            } else {
                Log.w(TAG, "Transient keystore error loading credentials; keeping vault intact", e)
            }
            null
        }
    }

    override fun save(credentials: SteamCredentials) = synchronized(lock) {
        val plain = toJson(credentials).toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(plain)
        prefs.edit()
            .putString(KEY_PAYLOAD, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .putString(KEY_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString(KEY_DISPLAY_NAME, credentials.displayName)
            .apply()
    }

    override fun updateCellId(cellId: Int) = synchronized(lock) {
        if (cellId <= 0) return
        val existing = load() ?: return
        if (existing.cellId != cellId) {
            save(existing.copy(cellId = cellId))
        }
    }

    override fun clear() = synchronized(lock) {
        prefs.edit().clear().apply()
    }

    /** Fast non-secret check without triggering Keystore decryption. */
    fun hasStoredSession(): Boolean = synchronized(lock) {
        prefs.contains(KEY_PAYLOAD) && prefs.contains(KEY_IV)
    }

    fun cachedAccountDisplayName(): String? = synchronized(lock) {
        prefs.getString(KEY_DISPLAY_NAME, null)?.takeIf { it.isNotBlank() }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val TAG = "SteamCredentialVault"
        const val DEFAULT_PREFS_NAME = "steam_credentials_v1"
        const val DEFAULT_KEY_ALIAS = "depotcore_steam_vault_aes256_gcm"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val KEY_PAYLOAD = "payload"
        private const val KEY_IV = "iv"
        private const val KEY_DISPLAY_NAME = "display_name"

        /**
         * Returns true only when decryption failed due to permanent key invalidation, authentication
         * tag mismatch, or corrupt persisted data. Transient AndroidKeyStore daemon / binder errors
         * return false so stored credentials are not wiped on a temporary glitch.
         */
        internal fun isPermanentVaultError(t: Throwable): Boolean {
            var cur: Throwable? = t
            while (cur != null) {
                when (cur) {
                    is AEADBadTagException,
                    is BadPaddingException,
                    is IllegalBlockSizeException,
                    is KeyPermanentlyInvalidatedException,
                    is UnrecoverableKeyException,
                    is InvalidKeyException,
                    is InvalidAlgorithmParameterException,
                    is IllegalArgumentException,
                    is JSONException,
                    -> return true
                }
                cur = cur.cause
            }
            return false
        }

        internal fun toJson(c: SteamCredentials): String = JSONObject().apply {
            put("accountName", c.accountName)
            put("steamId64", c.steamId64)
            put("refreshToken", c.refreshToken)
            c.guardData?.let { put("guardData", it) }
            put("cellId", c.cellId)
            c.personaName?.let { put("personaName", it) }
        }.toString()

        internal fun parseJson(raw: String): SteamCredentials? {
            val obj = JSONObject(raw)
            val name = obj.optString("accountName", "").trim()
            val token = obj.optString("refreshToken", "").trim()
            if (name.isEmpty() || token.isEmpty()) return null
            return SteamCredentials(
                accountName = name,
                steamId64 = obj.optLong("steamId64", 0L),
                refreshToken = token,
                guardData = obj.optString("guardData", "").takeIf { it.isNotBlank() },
                cellId = obj.optInt("cellId", 0),
                personaName = obj.optString("personaName", "").takeIf { it.isNotBlank() },
            )
        }
    }
}
