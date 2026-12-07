package com.winsmediatama.kenari.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.kenariDataStore: DataStore<Preferences> by preferencesDataStore(name = "kenari_user_prefs")

data class UserPreferences(
    val selectedTab: Int = 0,
    val categoryFilter: String = "INDUKAN",
    val masteranSelectedTrack: Int = 0,
    val masteranRepeatEnabled: Boolean = false,
    val autoRealtimeSyncEnabled: Boolean = true,
    val lastCloudSyncAt: Long = 0L
)

class UserPreferencesRepository(private val context: Context) {
    private object Keys {
        val SELECTED_TAB = intPreferencesKey("selected_tab")
        val CATEGORY_FILTER = stringPreferencesKey("category_filter")
        val MASTERAN_TRACK = intPreferencesKey("masteran_selected_track")
        val MASTERAN_REPEAT = booleanPreferencesKey("masteran_repeat_enabled")
        val AUTO_REALTIME_SYNC = booleanPreferencesKey("auto_realtime_sync_enabled")
        val LAST_CLOUD_SYNC_AT = longPreferencesKey("last_cloud_sync_at")
    }

    val preferencesFlow: Flow<UserPreferences> = context.kenariDataStore.data
        .catch { exception ->
            if (exception is IOException) emit(androidx.datastore.preferences.core.emptyPreferences())
            else throw exception
        }
        .map { prefs ->
            UserPreferences(
                selectedTab = (prefs[Keys.SELECTED_TAB] ?: 0).coerceIn(0, 5),
                categoryFilter = prefs[Keys.CATEGORY_FILTER]?.takeIf { it == "INDUKAN" || it == "ANAKAN" } ?: "INDUKAN",
                masteranSelectedTrack = (prefs[Keys.MASTERAN_TRACK] ?: 0).coerceIn(0, 2),
                masteranRepeatEnabled = prefs[Keys.MASTERAN_REPEAT] ?: false,
                autoRealtimeSyncEnabled = prefs[Keys.AUTO_REALTIME_SYNC] ?: true,
                lastCloudSyncAt = prefs[Keys.LAST_CLOUD_SYNC_AT] ?: 0L
            )
        }

    suspend fun setSelectedTab(tab: Int) {
        context.kenariDataStore.edit { it[Keys.SELECTED_TAB] = tab.coerceIn(0, 5) }
    }

    suspend fun setCategoryFilter(filter: String) {
        if (filter == "INDUKAN" || filter == "ANAKAN") {
            context.kenariDataStore.edit { it[Keys.CATEGORY_FILTER] = filter }
        }
    }

    suspend fun setMasteranTrack(trackIndex: Int) {
        context.kenariDataStore.edit { it[Keys.MASTERAN_TRACK] = trackIndex.coerceIn(0, 2) }
    }

    suspend fun setMasteranRepeat(enabled: Boolean) {
        context.kenariDataStore.edit { it[Keys.MASTERAN_REPEAT] = enabled }
    }

    suspend fun setAutoRealtimeSync(enabled: Boolean) {
        context.kenariDataStore.edit { it[Keys.AUTO_REALTIME_SYNC] = enabled }
    }

    suspend fun setLastCloudSyncAt(timestampMillis: Long) {
        context.kenariDataStore.edit { it[Keys.LAST_CLOUD_SYNC_AT] = timestampMillis }
    }
}
