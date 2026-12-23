package dev.hamstercage.capture

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.hamstercage.offices.OfficeRegistrationIntent
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.flow.first

private val Context.fenceInventoryPreferences by preferencesDataStore("fence_inventory")
private val GENERATION = longPreferencesKey("generation")
private val REQUEST_IDS = stringSetPreferencesKey("request_ids")
private val GEOMETRY = stringSetPreferencesKey("office_geometry_sha256")

/** Request IDs are journaled before an add, because cancellation may still leave a platform fence. */
interface FenceInventory {
    suspend fun read(): FenceInventoryState?
    suspend fun save(generation: Long, ids: Set<String>, geometry: Map<String, String> = emptyMap())
}

data class FenceInventoryState(val generation: Long, val ids: Set<String>,
    val geometry: Map<String, String> = emptyMap())

/** Hashes configured boundaries only; no sampled location or raw coordinates reach storage. */
internal fun geometryFingerprint(office: OfficeRegistrationIntent): String {
    val id = office.officeId.toByteArray(Charsets.UTF_8)
    val encoded = ByteBuffer.allocate(Int.SIZE_BYTES + id.size + 2 * Long.SIZE_BYTES + Int.SIZE_BYTES)
        .putInt(id.size).put(id)
        .putLong(java.lang.Double.doubleToRawLongBits(office.latitude))
        .putLong(java.lang.Double.doubleToRawLongBits(office.longitude))
        .putInt(java.lang.Float.floatToRawIntBits(office.radiusMeters)).array()
    return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(encoded))
}

internal class LocalFenceInventory(context: Context) : FenceInventory {
    private val preferences = context.applicationContext.fenceInventoryPreferences

    override suspend fun read(): FenceInventoryState? {
        val saved = preferences.data.first()
        val generation = saved[GENERATION] ?: return null
        require(generation >= 0)
        val geometry = saved[GEOMETRY].orEmpty().associate { entry ->
            val separator = entry.indexOf('\u0000')
            require(separator > 0) { "Invalid fence geometry record" }
            entry.substring(0, separator) to entry.substring(separator + 1)
        }
        require(geometry.keys.all { it in saved[REQUEST_IDS].orEmpty() })
        return FenceInventoryState(generation, saved[REQUEST_IDS].orEmpty().toSet(), geometry)
    }

    override suspend fun save(generation: Long, ids: Set<String>, geometry: Map<String, String>) {
        require(generation >= 0 && geometry.keys.all { it in ids && '\u0000' !in it })
        preferences.edit {
            it[GENERATION] = generation
            it[REQUEST_IDS] = ids.toSet()
            it[GEOMETRY] = geometry.mapTo(mutableSetOf()) { (id, digest) -> "$id\u0000$digest" }
        }
    }
}
