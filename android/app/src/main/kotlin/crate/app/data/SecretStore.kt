package crate.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import crate.core.Session
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.core.content.edit

/** Every signed-in account, and which of them is on screen. */
@Serializable
data class Accounts(val sessions: List<Session> = emptyList(), val active: String? = null)

/** Tells accounts on different servers apart, on this phone only. */
val Session.key: String get() = digest(baseUrl + "\n" + userName)

/** A short name for a file or a record that says nothing about what it stands for. */
fun digest(text: String) =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

/** Keeps the signed-in accounts, and the keys to crate servers, encrypted with a key that never leaves the phone's key store. */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("account", Context.MODE_PRIVATE)

    fun accounts(): Accounts = read(FIELD)?.let { runCatching { Json.decodeFromString<Accounts>(it) }.getOrNull() } ?: Accounts()

    fun save(accounts: Accounts) =
        if (accounts.sessions.isEmpty()) clear(FIELD) else write(FIELD, Json.encodeToString(Accounts.serializer(), accounts))

    fun read(field: String): String? {
        val saved = prefs.getString(field, null) ?: return null
        return try {
            val bytes = Base64.decode(saved, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV))
            String(cipher.doFinal(bytes, IV, bytes.size - IV))
        } catch (e: Exception) {
            // A lost key means signing in again; the downloads are keyed separately and stay.
            Log.w("crate", "A saved sign-in could not be read: ${e.javaClass.simpleName}")
            null
        }
    }

    fun write(field: String, text: String) {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(text.toByteArray())
        prefs.edit { putString(field, Base64.encodeToString(bytes, Base64.NO_WRAP)) }
    }

    fun clear(field: String) = prefs.edit { remove(field) }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "crate-account"
        const val CIPHER = "AES/GCM/NoPadding"
        const val FIELD = "accounts"
        const val IV = 12
    }
}
