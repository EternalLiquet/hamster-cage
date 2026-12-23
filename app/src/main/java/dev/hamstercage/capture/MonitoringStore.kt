package dev.hamstercage.capture

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.Preferences
import dev.hamstercage.privacy.PrivacyResetState
import dev.hamstercage.privacy.PrivacyResetStore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.monitoringPreferences by preferencesDataStore("attendance_monitoring")
private val RUNS = stringPreferencesKey("weekday_runs")
private val ENABLED = booleanPreferencesKey("enabled")
private val VERIFIED = longPreferencesKey("last_verified_ms")
private val RESULT = stringPreferencesKey("last_result")
private val FIX_ACCURACY = floatPreferencesKey("last_fix_accuracy_meters")

data class MonitoringState(val enabled: Boolean = true, val lastVerifiedAt: Instant? = null,
    val lastResult: String? = null, val lastFixAccuracyMeters: Float? = null)

/** Holds only a user switch and sanitized health; coordinates remain transient. */
internal object MonitoringStore {
    fun state(context: Context): Flow<MonitoringState> = context.applicationContext.monitoringPreferences.data
        .map { MonitoringState(it[ENABLED] ?: true, it[VERIFIED]?.let(Instant::ofEpochMilli),
            it[RESULT], it[FIX_ACCURACY]) }
        .catch { if (it is CancellationException) throw it else emit(MonitoringState(enabled = false, lastResult = "Unavailable")) }

    suspend fun read(context: Context): MonitoringState = state(context).first()

    suspend fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.monitoringPreferences.edit { it[ENABLED] = enabled }
    }

    suspend fun record(context: Context, result: String, verifiedAt: Instant? = null,
        accuracyMeters: Float? = null) {
        require(accuracyMeters == null || accuracyMeters.isFinite() && accuracyMeters in 0f..10000f)
        context.applicationContext.monitoringPreferences.edit {
            it[RESULT] = result
            if (verifiedAt != null) it[VERIFIED] = verifiedAt.toEpochMilli()
            if (accuracyMeters == null) it.remove(FIX_ACCURACY) else it[FIX_ACCURACY] = accuracyMeters
        }
    }

    fun runs(context: Context): Flow<List<WeekdayCheck>?> = context.applicationContext.monitoringPreferences.data
        .map<Preferences, List<WeekdayCheck>?> { WeekdayCheckLog.decode(it[RUNS]) }
        .catch { if (it is CancellationException) throw it else emit(null) }

    /** A worker from an earlier generation must never recreate deleted diagnostics. */
    suspend fun recordRun(context: Context, reset: PrivacyResetState.Idle, entry: WeekdayCheck) {
        try {
            withTimeoutOrNull(3_000) { CaptureWriteGate.mutex.withLock {
                if (PrivacyResetStore.read(context) != reset) return@withLock
                context.applicationContext.monitoringPreferences.edit { preferences ->
                    if (preferences[ENABLED] == false) return@edit
                    preferences[RUNS] = WeekdayCheckLog.update(preferences[RUNS], entry)
                    val message = when (entry.outcome) {
                        WeekdayOutcome.STORAGE_UNAVAILABLE -> "Attendance storage unavailable"
                        WeekdayOutcome.PREREQUISITES_MISSING -> "Location permission or service unavailable"
                        WeekdayOutcome.REGISTRATION_FAILED -> "Office registration unavailable"
                        WeekdayOutcome.FIX_UNAVAILABLE -> "Location check unavailable"
                        WeekdayOutcome.CHECK_FAILED -> "Check unavailable"
                        else -> null
                    }
                    if (message != null) {
                        preferences[RESULT] = message
                        preferences.remove(FIX_ACCURACY)
                    }
                }
            } }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Diagnostic storage is best effort. */ }
    }

    suspend fun clearDiagnostics(context: Context) {
        context.applicationContext.monitoringPreferences.edit {
            it.remove(RUNS)
            it.remove(VERIFIED)
            it.remove(RESULT)
            it.remove(FIX_ACCURACY)
        }
    }
}
