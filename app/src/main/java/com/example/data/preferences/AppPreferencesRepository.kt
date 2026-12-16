package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.kiwaPreferencesStore: DataStore<Preferences> by preferencesDataStore(
    name = "kiwasync_preferences",
)

data class AppPreferences(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val reduceMotion: Boolean = false,
    val maxConcurrentTransfers: Int = 2,
)

class AppPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.kiwaPreferencesStore)

    val preferences: Flow<AppPreferences> = dataStore.data.map { prefs ->
        AppPreferences(
            themeMode = ThemeMode.fromStorage(prefs[KEY_THEME_MODE]),
            reduceMotion = prefs[KEY_REDUCE_MOTION] ?: false,
            maxConcurrentTransfers = (prefs[KEY_MAX_TRANSFERS] ?: 2).coerceIn(1, 4),
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = mode.storageValue
        }
    }

    suspend fun setReduceMotion(reduce: Boolean) {
        dataStore.edit { prefs ->
            prefs[KEY_REDUCE_MOTION] = reduce
        }
    }

    suspend fun setMaxConcurrentTransfers(count: Int) {
        dataStore.edit { prefs ->
            prefs[KEY_MAX_TRANSFERS] = count.coerceIn(1, 4)
        }
    }

    companion object {
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        private val KEY_MAX_TRANSFERS = intPreferencesKey("max_concurrent_transfers")
    }
}
