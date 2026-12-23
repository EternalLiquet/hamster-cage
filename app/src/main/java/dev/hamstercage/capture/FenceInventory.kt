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
private val OFFICE_VERSIONS = stringSetPreferencesKey("office_versions")

/** Request IDs are journaled before an add, because cancellation may still leave a platform fence. */
interface FenceInventory {
    suspend fun read(): FenceInventoryState?
    suspend fun save(generation: Long, ids: Set<String>, versions: Map<String, Long> = emptyMap())
}

data class FenceInventoryState(val generation: Long, val ids: Set<String>,
    val versions: Map<String, Long> = emptyMap())

internal class LocalFenceInventory(context: Context) : FenceInventory {
    private val preferences = context.applicationContext.fenceInventoryPreferences

    override suspend fun read(): FenceInventoryState? {
        val saved = preferences.data.first()
        val generation = saved[GENERATION] ?: return null
        require(generation >= 0)
        val versions = saved[OFFICE_VERSIONS].orEmpty().associate { entry ->
            val separator = entry.indexOf('\u0000')
            require(separator > 0) { "Invalid fence version record" }
            entry.substring(0, separator) to entry.substring(separator + 1).toLong()
        }
        require(versions.keys.all { it in saved[REQUEST_IDS].orEmpty() })
        return FenceInventoryState(generation, saved[REQUEST_IDS].orEmpty().toSet(), versions)
    }

    override suspend fun save(generation: Long, ids: Set<String>, versions: Map<String, Long>) {
        require(generation >= 0 && versions.keys.all { it in ids && '\u0000' !in it })
        preferences.edit {
            it[GENERATION] = generation
            it[REQUEST_IDS] = ids.toSet()
            it[OFFICE_VERSIONS] = versions.mapTo(mutableSetOf()) { (id, version) -> "$id\u0000$version" }
        }
    }
}
