package com.example.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.core.storage.CacheManager
import com.example.core.transfer.ConflictPolicy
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
    val bandwidthLimitMbPerSec: Int = 0, // 0 = sin límite
    val unmeteredNetworkOnly: Boolean = true,
    val requireBatteryNotLow: Boolean = true,
    val defaultConflictPolicy: ConflictPolicy = ConflictPolicy.SKIP,
    val verifyWithHashByDefault: Boolean = true,
    val keepOriginalsByDefault: Boolean = true,
    val tempCacheLimitMb: Int = CacheManager.DEFAULT_TEMP_LIMIT_MB,
    val lastCacheCleanupEpochMs: Long = 0L,
    val autoCacheCleanupEnabled: Boolean = true,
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
            bandwidthLimitMbPerSec = (prefs[KEY_BW_LIMIT] ?: 0).coerceIn(0, 100),
            unmeteredNetworkOnly = prefs[KEY_UNMETERED_ONLY] ?: true,
            requireBatteryNotLow = prefs[KEY_BATTERY_NOT_LOW] ?: true,
            defaultConflictPolicy = ConflictPolicy.fromStorage(prefs[KEY_CONFLICT_POLICY]),
            verifyWithHashByDefault = prefs[KEY_VERIFY_HASH] ?: true,
            keepOriginalsByDefault = prefs[KEY_KEEP_ORIGINALS] ?: true,
            tempCacheLimitMb = (prefs[KEY_TEMP_CACHE_LIMIT_MB] ?: CacheManager.DEFAULT_TEMP_LIMIT_MB)
                .coerceIn(CacheManager.MIN_TEMP_LIMIT_MB, CacheManager.MAX_TEMP_LIMIT_MB),
            lastCacheCleanupEpochMs = prefs[KEY_LAST_CACHE_CLEANUP_MS] ?: 0L,
            autoCacheCleanupEnabled = prefs[KEY_AUTO_CACHE_CLEANUP] ?: true,
        )
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        dataStore.edit { it[KEY_THEME_MODE] = mode.storageValue }
    }

    suspend fun setReduceMotion(reduce: Boolean) {
        dataStore.edit { it[KEY_REDUCE_MOTION] = reduce }
    }

    suspend fun setMaxConcurrentTransfers(count: Int) {
        dataStore.edit { it[KEY_MAX_TRANSFERS] = count.coerceIn(1, 4) }
    }

    suspend fun setBandwidthLimitMbPerSec(limit: Int) {
        dataStore.edit { it[KEY_BW_LIMIT] = limit.coerceIn(0, 100) }
    }

    suspend fun setUnmeteredNetworkOnly(enabled: Boolean) {
        dataStore.edit { it[KEY_UNMETERED_ONLY] = enabled }
    }

    suspend fun setRequireBatteryNotLow(enabled: Boolean) {
        dataStore.edit { it[KEY_BATTERY_NOT_LOW] = enabled }
    }

    suspend fun setDefaultConflictPolicy(policy: ConflictPolicy) {
        dataStore.edit { it[KEY_CONFLICT_POLICY] = policy.storageValue }
    }

    suspend fun setVerifyWithHashByDefault(enabled: Boolean) {
        dataStore.edit { it[KEY_VERIFY_HASH] = enabled }
    }

    suspend fun setKeepOriginalsByDefault(enabled: Boolean) {
        dataStore.edit { it[KEY_KEEP_ORIGINALS] = enabled }
    }

    suspend fun setTempCacheLimitMb(limitMb: Int) {
        val clamped = limitMb.coerceIn(CacheManager.MIN_TEMP_LIMIT_MB, CacheManager.MAX_TEMP_LIMIT_MB)
        dataStore.edit { it[KEY_TEMP_CACHE_LIMIT_MB] = clamped }
    }

    suspend fun setLastCacheCleanupEpochMs(epochMs: Long) {
        dataStore.edit { it[KEY_LAST_CACHE_CLEANUP_MS] = epochMs.coerceAtLeast(0L) }
    }

    suspend fun setAutoCacheCleanupEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_AUTO_CACHE_CLEANUP] = enabled }
    }

    companion object {
        private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        private val KEY_REDUCE_MOTION = booleanPreferencesKey("reduce_motion")
        private val KEY_MAX_TRANSFERS = intPreferencesKey("max_concurrent_transfers")
        private val KEY_BW_LIMIT = intPreferencesKey("bandwidth_limit_mbps")
        private val KEY_UNMETERED_ONLY = booleanPreferencesKey("unmetered_network_only")
        private val KEY_BATTERY_NOT_LOW = booleanPreferencesKey("require_battery_not_low")
        private val KEY_CONFLICT_POLICY = stringPreferencesKey("default_conflict_policy")
        private val KEY_VERIFY_HASH = booleanPreferencesKey("verify_with_hash_default")
        private val KEY_KEEP_ORIGINALS = booleanPreferencesKey("keep_originals_default")
        private val KEY_TEMP_CACHE_LIMIT_MB = intPreferencesKey("temp_cache_limit_mb")
        private val KEY_LAST_CACHE_CLEANUP_MS = longPreferencesKey("last_cache_cleanup_epoch_ms")
        private val KEY_AUTO_CACHE_CLEANUP = booleanPreferencesKey("auto_cache_cleanup_enabled")
    }
}
