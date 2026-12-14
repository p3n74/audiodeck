package com.p3n74.audiodeck

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

data class SavedPair(val hostId: String, val token: String)

class PairStore private constructor(private val prefs: SharedPreferences) {
    fun deviceId(): String {
        val existing = prefs.getString(KEY_DEVICE, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE, created).apply()
        return created
    }

    fun pair(): SavedPair? {
        val hostId = prefs.getString(KEY_HOST, null) ?: return null
        val token = prefs.getString(KEY_TOKEN, null) ?: return null
        if (hostId.isBlank() || token.isBlank()) return null
        return SavedPair(hostId, token)
    }

    fun save(hostId: String, token: String) {
        prefs.edit().putString(KEY_HOST, hostId).putString(KEY_TOKEN, token).apply()
    }

    fun clearPair() {
        prefs.edit().remove(KEY_HOST).remove(KEY_TOKEN).apply()
    }

    companion object {
        private const val KEY_DEVICE = "deviceId"
        private const val KEY_HOST = "hostId"
        private const val KEY_TOKEN = "token"

        fun open(context: Context): PairStore {
            val prefs = try {
                val key = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    "audiodeck.pair",
                    key,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (_: Exception) {
                context.getSharedPreferences("audiodeck.pair.plain", Context.MODE_PRIVATE)
            }
            return PairStore(prefs)
        }
    }
}
