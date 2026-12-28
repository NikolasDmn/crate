package crate.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import crate.core.Session
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import androidx.core.content.edit

/** Keeps the signed-in account encrypted with a key that never leaves the phone's key store. */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("account", Context.MODE_PRIVATE)

    fun load(): Session? {
        val saved = prefs.getString(FIELD, null) ?: return null
        return try {
            val bytes = Base64.decode(saved, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, IV))
            Json.decodeFromString<Session>(String(cipher.doFinal(bytes, IV, bytes.size - IV)))
        } catch (e: Exception) {
            // A lost key means signing in again; the downloads are keyed separately and stay.
            Log.w("crate", "The saved account could not be read: ${e.javaClass.simpleName}")
            null
        }
    }

    fun save(session: Session) {
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(Json.encodeToString(Session.serializer(), session).toByteArray())
        prefs.edit { putString(FIELD, Base64.encodeToString(bytes, Base64.NO_WRAP)) }
    }

    fun clear() = prefs.edit { remove(FIELD) }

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
        const val FIELD = "session"
        const val IV = 12
    }
}
