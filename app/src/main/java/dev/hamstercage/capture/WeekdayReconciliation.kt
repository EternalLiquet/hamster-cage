package dev.hamstercage.capture

import android.content.Context
import android.os.SystemClock
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.hamstercage.data.HamsterRepository
import dev.hamstercage.data.RegistrationReason
import dev.hamstercage.data.AppSnapshot
import dev.hamstercage.data.RecordedEvent
import dev.hamstercage.data.StorageState
import dev.hamstercage.data.PRESENCE_CORROBORATION
import dev.hamstercage.data.needsPresenceCorroboration
import dev.hamstercage.domain.Transition
import dev.hamstercage.domain.RawEvent
import dev.hamstercage.location.LocationPermissions
import dev.hamstercage.location.LocationSetup
import dev.hamstercage.offices.OfficeLocationServices
import dev.hamstercage.privacy.PrivacyResetState
import dev.hamstercage.privacy.PrivacyResetStore
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The single periodic path is inexact; only work inside the policy window requests location. */
internal object WeekdayReconciliation {
    internal const val NAME = "weekday-office-state-reconciliation"

    fun schedule(context: Context, needsFastCheck: Boolean, initialDelayMinutes: Long = 0L) {
        val minutes = reconciliationIntervalMinutes(needsFastCheck)
        val request = PeriodicWorkRequestBuilder<WeekdayReconciliationWorker>(minutes, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .apply { if (initialDelayMinutes > 0) setInitialDelay(initialDelayMinutes, TimeUnit.MINUTES) }
            .build()
        // UPDATE preserves the existing work while changing its interval as office state changes.
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
            .result.get(3, TimeUnit.SECONDS)
    }

    fun cancel(context: Context) { WorkManager.getInstance(context).cancelUniqueWork(NAME) }
}

/** WorkManager's 15-minute minimum is the shortest supported periodic backstop. */
internal fun reconciliationIntervalMinutes(needsFastCheck: Boolean) = if (needsFastCheck) 15L else 30L

internal fun needsFastReconciliation(snapshot: AppSnapshot, now: Instant): Boolean =
    snapshot.derive(now).sessions.any { session -> session.isOpen && session.manualSessionId == null &&
        snapshot.offices.any { it.id == session.officeId && it.enabled && it.countsTowardAttendance } } ||
        snapshot.input(now).unconfirmedExitIds.isNotEmpty()

/** Background receivers/workers cannot rely on the activity to observe a changed session. */
internal suspend fun updateReconciliationAfterObservation(context: Context, snapshot: AppSnapshot, now: Instant,
    initialDelayMinutes: Long = 0L, beforeRefresh: Boolean = false) {
    scheduleWeekdayChecksBestEffort(
        schedule = {
            val enqueue = { WeekdayReconciliation.schedule(context, needsFastReconciliation(snapshot, now), initialDelayMinutes) }
            if (beforeRefresh) ensureRecoveryScheduled(enqueue) else enqueue()
        },
        reportFailure = { MonitoringStore.record(context, "Weekday checks unavailable; open app to retry") })
}

internal suspend fun scheduleWeekdayChecksBestEffort(schedule: suspend () -> Unit,
    reportFailure: suspend () -> Unit) {
    try { schedule() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) {
        try { reportFailure() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { Unit }
    }
}

internal fun insideReconciliationWindow(now: Instant, zone: ZoneId): Boolean {
    val local = now.atZone(zone)
    return local.dayOfWeek in DayOfWeek.MONDAY..DayOfWeek.FRIDAY &&
        local.hour in 7..18
}

internal fun canRequestReconciliationFix(now: Instant, zone: ZoneId, enabled: Boolean,
    setup: LocationSetup, coverage: CoverageLedger, privacyIdle: Boolean): Boolean =
    insideReconciliationWindow(now, zone) && enabled && privacyIdle && setup.prerequisitesReady &&
        coverage.registration == RegistrationStatus.ACTIVE && coverage.outageStartedAt == null &&
        coverage.policyZoneId == zone

/** Current-state evidence only. ABSENCE leaves an old, unobserved span for review. */
internal fun reconciliationFacts(snapshot: AppSnapshot, coverage: CoverageLedger, now: Instant,
    fixAt: Instant, officeId: String?, accuracyMeters: Float? = null): List<RecordedEvent> {
    // An already persisted fix is not a second independent observation on replay.
    if (snapshot.eventEvidence.any { it.observedLocationAt == fixAt &&
            it.event.officeId == officeId && it.event.transition == Transition.PRESENCE }) return emptyList()
    val active = snapshot.derive(now).sessions.filter { it.isOpen }
    val open = active.filter { it.manualSessionId == null }
    // An EXIT can close the derived session before confirmation arrives. A later
    // decisive outside fix must still resolve that final uncertain boundary.
    val unconfirmedIds = snapshot.input(now).unconfirmedExitIds
    val unresolvedExits = snapshot.events.filter { it.id in unconfirmedIds }
        .map { it.officeId }
    val absent = (open.map { it.officeId } + unresolvedExits).filter { it != officeId }.distinct()
    val facts = absent.map { id -> RecordedEvent(RawEvent(HamsterRepository.newId(), id,
        Transition.ABSENCE, fixAt), now, fixAt, "BACKGROUND_LOCATION_RECONCILIATION", accuracyMeters) }.toMutableList()
    if (officeId != null) {
        when (canOpenFromObservation(snapshot, officeId, coverage, fixAt, now)) {
          null -> {
            facts += RecordedEvent(RawEvent(HamsterRepository.newId(), officeId,
                Transition.PRESENCE, fixAt), now, fixAt, "BACKGROUND_LOCATION_RECONCILIATION", accuracyMeters)
          }
          ReconcileOutcome.ALREADY_PRESENT -> if (needsPresenceCorroboration(snapshot, now, officeId)) {
            // A routine inside check bounds credit if a subsequent departure is lost.
            // It corroborates the current visit without restarting arrival grace.
            facts += RecordedEvent(RawEvent(HamsterRepository.newId(), officeId,
                Transition.PRESENCE, fixAt), now, fixAt, PRESENCE_CORROBORATION, accuracyMeters)
          }
          ReconcileOutcome.OVERLAPPING_OFFICES -> {
            // A decisive fix in B closes the sole open A at the same observed time.
            // Multiple or manual open visits remain ambiguous.
            if (active.size != 1 || open.size != 1 || open.single().officeId !in absent)
                return emptyList()
            facts += RecordedEvent(RawEvent(HamsterRepository.newId(), officeId,
                Transition.PRESENCE, fixAt), now, fixAt, "BACKGROUND_LOCATION_RECONCILIATION", accuracyMeters)
          }
          else -> return emptyList()
        }
    }
    return facts
}

/** A one-shot fix per eligible run. Never retains coordinates or starts a service. */
class WeekdayReconciliationWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val context get() = applicationContext

    override suspend fun doWork(): Result {
        val reset = PrivacyResetStore.read(context) as? PrivacyResetState.Idle ?: return Result.success()
        if (!MonitoringStore.read(context).enabled) return Result.success()
        val repository = HamsterRepository.get(context)
        val initial = repository.state.first() as? StorageState.Ready
        val started = captureNow()
        if (initial != null && (!insideReconciliationWindow(started, initial.snapshot.policy.zoneId) ||
                initial.snapshot.offices.none { it.enabled })) return Result.success()

        val entry = WeekdayCheck(started, runAttemptCount.coerceAtMost(2), WeekdayOutcome.STARTED)
        MonitoringStore.recordRun(context, reset, entry)
        val outcome = try {
            if (initial == null) WeekdayOutcome.STORAGE_UNAVAILABLE
            else checkOffice(repository, initial.snapshot, reset)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            WeekdayOutcome.CHECK_FAILED
        }
        if (outcome == WeekdayOutcome.PREREQUISITES_MISSING && initial != null) {
            // A lost permission or service can invalidate a fence even in a surviving process.
            // Keep the periodic opportunity, but require recovery before the next fix.
            try {
                withTimeoutOrNull(3_000) { CaptureWriteGate.mutex.withLock {
                    if (PrivacyResetStore.read(context) == reset && MonitoringStore.read(context).enabled &&
                        !LocationPermissions.read(context).prerequisitesReady) {
                        CaptureHealth.registration(RegistrationStatus.NEEDS_SETUP)
                        CoverageStore.change(context) { it.outage(captureNow(), initial.snapshot.policy.zoneId) }
                    }
                } }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* No location request is allowed until prerequisites return. */ }
        }
        MonitoringStore.recordRun(context, reset, entry.copy(outcome = outcome))
        return if (outcome.retry(runAttemptCount)) Result.retry() else Result.success()
    }

    private suspend fun checkOffice(repository: HamsterRepository, initial: AppSnapshot,
        reset: PrivacyResetState.Idle): WeekdayOutcome {
        if (!LocationPermissions.read(context).prerequisitesReady) return WeekdayOutcome.PREREQUISITES_MISSING
        try {
            withTimeoutOrNull(20_000) {
                CaptureController.get(context).refreshIfNeededForProcess(RegistrationReason.PERIODIC_VERIFICATION)
            } ?: return WeekdayOutcome.REGISTRATION_FAILED
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return WeekdayOutcome.REGISTRATION_FAILED }
        val coverage = CoverageStore.state(context).first()
        val initialVersions = repository.officeVersions(initial.offices.map { it.id })
        if (PrivacyResetStore.read(context) != reset || !MonitoringStore.read(context).enabled ||
            !insideReconciliationWindow(Instant.now(), initial.policy.zoneId)) return WeekdayOutcome.CHANGED
        val setup = LocationPermissions.read(context)
        if (!setup.prerequisitesReady) return WeekdayOutcome.PREREQUISITES_MISSING
        if (!canRequestReconciliationFix(Instant.now(), initial.policy.zoneId, true, setup, coverage, true))
            return WeekdayOutcome.REGISTRATION_FAILED

        val fix = try {
            withTimeoutOrNull(20_000) {
                OfficeLocationServices(context).captureFix(freshAfterRequest = true)
            } ?: return WeekdayOutcome.FIX_UNAVAILABLE
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return WeekdayOutcome.FIX_UNAVAILABLE }

        return withTimeoutOrNull(8_000) { CaptureWriteGate.mutex.withLock {
            val now = captureNow()
            val state = repository.state.first() as? StorageState.Ready
                ?: return@withLock WeekdayOutcome.STORAGE_UNAVAILABLE
            val snapshot = state.snapshot
            if (PrivacyResetStore.read(context) != reset || !MonitoringStore.read(context).enabled ||
                snapshot.offices != initial.offices || snapshot.policy.zoneId != initial.policy.zoneId ||
                repository.officeVersions(snapshot.offices.map { it.id }) != initialVersions)
                return@withLock WeekdayOutcome.CHANGED
            val currentSetup = LocationPermissions.read(context)
            if (!currentSetup.prerequisitesReady) return@withLock WeekdayOutcome.PREREQUISITES_MISSING
            val currentCoverage = CoverageStore.state(context).first()
            if (!canRequestReconciliationFix(now, snapshot.policy.zoneId, true, currentSetup, currentCoverage, true))
                return@withLock WeekdayOutcome.CHANGED

            val age = SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos
            val wallAge = now.toEpochMilli() - fix.time
            val accuracy = fix.accuracy.takeIf { fix.hasAccuracy() && it.isFinite() && it in 0f..10000f }
            val observedAt = Instant.ofEpochMilli(fix.time)
            if (fixFreshnessFailure(fix.time, currentCoverage.recoveryBoundaryAt?.toEpochMilli()
                    ?: Long.MAX_VALUE, wallAge, age, fix.hasAccuracy()) != null) {
                MonitoringStore.record(context, "Stale location; retry later", accuracyMeters = accuracy)
                return@withLock WeekdayOutcome.STALE
            }
            if (snapshot.events.any { it.at > observedAt }) {
                MonitoringStore.record(context, "Newer boundary event; retry later")
                return@withLock WeekdayOutcome.CHANGED
            }
            val (outcome, office) = decidePresence(snapshot.offices, fix.latitude, fix.longitude,
                fix.accuracy, wallAge)
            if (outcome !in setOf(ReconcileOutcome.CONFIRMED, ReconcileOutcome.OUTSIDE)) {
                MonitoringStore.record(context, when (outcome) {
                    ReconcileOutcome.UNCERTAIN_BOUNDARY, ReconcileOutcome.OVERLAPPING_OFFICES -> "Office boundary uncertain"
                    else -> "Location not precise enough"
                }, accuracyMeters = accuracy)
                return@withLock WeekdayOutcome.UNCERTAIN
            }
            val events = reconciliationFacts(snapshot, currentCoverage, now, observedAt, office?.id, fix.accuracy)
            if (events.isNotEmpty()) repository.appendRawEvents(events)
            CoverageStore.change(context) { it.observed(observedAt) }
            MonitoringStore.record(context, if (office == null) "Outside offices" else "Inside office", observedAt,
                fix.accuracy)
            if (events.isNotEmpty()) {
                updateReconciliationAfterObservation(context,
                    snapshot.copy(eventEvidence = snapshot.eventEvidence + events), now)
            }
            if (office == null) WeekdayOutcome.OUTSIDE else WeekdayOutcome.CONFIRMED
        } } ?: WeekdayOutcome.CHECK_FAILED
    }
}
