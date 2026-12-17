package io.github.aedev.flow.data.whisper

import android.content.Context
import androidx.datastore.preferences.core.edit
import com.halffd.whispersubs.server.ServerConfig
import io.github.aedev.flow.data.local.safePreferencesDataStore
import io.github.aedev.flow.data.profile.StoreScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Which WhisperSubs server Flow talks to.
 *
 * A surface has no business knowing a URL, so the address lives here and every
 * server-backed screen reads [config]. The emulator default (10.0.2.2) is what
 * a phone on the same machine sees when the server runs there; a real device
 * needs the desktop's LAN address, which is exactly the kind of thing a user
 * should set once and never think about again.
 */
private val Context.whisperServerStore by safePreferencesDataStore(
    name = "whisper_server",
    scope = StoreScope.DEVICE,
)

class WhisperServerPreferences(private val context: Context) {

    val config: Flow<ServerConfig> =
        context.whisperServerStore.data.map { prefs ->
            ServerConfig(
                baseUrl = prefs[Keys.BASE_URL] ?: "http://10.0.2.2:8000",
                apiKey = prefs[Keys.API_KEY],
            )
        }

    suspend fun setBaseUrl(url: String) {
        context.whisperServerStore.edit { it[Keys.BASE_URL] = url.trim().trimEnd('/') }
    }

    suspend fun setApiKey(key: String?) {
        context.whisperServerStore.edit { prefs ->
            if (key.isNullOrBlank()) prefs.remove(Keys.API_KEY) else prefs[Keys.API_KEY] = key
        }
    }

    private object Keys {
        val BASE_URL = androidx.datastore.preferences.core.stringPreferencesKey("base_url")
        val API_KEY = androidx.datastore.preferences.core.stringPreferencesKey("api_key")
    }
}