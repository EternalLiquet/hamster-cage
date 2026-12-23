package dev.hamstercage.capture

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.fenceInventoryPreferences by preferencesDataStore("fence_inventory")
private val GENERATION = longPreferencesKey("generation")
private val REQUEST_IDS = stringSetPreferencesKey("request_ids")

/** Request IDs are journaled before an add, because cancellation may still leave a platform fence. */
interface FenceInventory {
    suspend fun read(): FenceInventoryState?
    suspend fun save(generation: Long, ids: Set<String>)
}

data class FenceInventoryState(val generation: Long, val ids: Set<String>)

internal class LocalFenceInventory(context: Context) : FenceInventory {
    private val preferences = context.applicationContext.fenceInventoryPreferences

    override suspend fun read(): FenceInventoryState? {
        val saved = preferences.data.first()
        val generation = saved[GENERATION] ?: return null
        require(generation >= 0)
        return FenceInventoryState(generation, saved[REQUEST_IDS].orEmpty().toSet())
    }

    override suspend fun save(generation: Long, ids: Set<String>) {
        require(generation >= 0)
        preferences.edit {
            it[GENERATION] = generation
            it[REQUEST_IDS] = ids.toSet()
        }
    }
}
