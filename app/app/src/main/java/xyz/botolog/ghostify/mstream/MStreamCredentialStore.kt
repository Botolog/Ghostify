package xyz.botolog.ghostify.mstream

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the single mStream account secret outside the Room database.
 *
 * Implementations must never log the value. The production implementation
 * encrypts it with an Android Keystore key before writing to private app
 * storage; tests use [InMemoryMStreamCredentialStore].
 */
interface MStreamCredentialStore {
    /** True when a non-blank credential is currently stored. */
    fun hasCredential(): Boolean

    /** Returns the stored credential, or null when none is saved. */
    fun readCredential(): String?

    /** Saves [value]; a blank value clears the stored credential. */
    fun writeCredential(value: String)

    /** Removes any saved credential. */
    fun clear()
}

/** In-memory implementation used by tests and non-Android previews. */
class InMemoryMStreamCredentialStore(initial: String = "") : MStreamCredentialStore {
    private var stored: String? = initial.takeIf { it.isNotBlank() }

    override fun hasCredential(): Boolean = !stored.isNullOrBlank()
    override fun readCredential(): String? = stored
    override fun writeCredential(value: String) {
        stored = value.takeIf { it.isNotBlank() }
    }
    override fun clear() {
        stored = null
    }
}

/**
 * Android Keystore AES/GCM implementation backed by a private SharedPreferences file.
 *
 * The ciphertext and IV are stored as Base64 strings; the AES key never leaves the
 * Android Keystore. If the keystore entry is invalidated (e.g. after a backup
 * restore) the old ciphertext is discarded and the user must re-enter the secret.
 */
class AndroidMStreamCredentialStore(context: Context) : MStreamCredentialStore {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun hasCredential(): Boolean = !readCredential().isNullOrBlank()

    override fun readCredential(): String? {
        val payload = prefs.getString(KEY_PAYLOAD, null) ?: return null
        return try {
            val parts = payload.split(':')
            if (parts.size != 2) {
                clear()
                return null
            }
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val ciphertext = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = cipher.doFinal(ciphertext)
            String(plain, Charsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            clear()
            null
        }
    }

    override fun writeCredential(value: String) {
        if (value.isBlank()) {
            clear()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val encoded = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        prefs.edit().putString(KEY_PAYLOAD, encoded).apply()
    }

    override fun clear() {
        prefs.edit().remove(KEY_PAYLOAD).apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS_NAME = "ghostify_mstream_credentials"
        const val KEY_PAYLOAD = "encrypted_credential"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "ghostify_mstream_credential_key"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
    }
}
