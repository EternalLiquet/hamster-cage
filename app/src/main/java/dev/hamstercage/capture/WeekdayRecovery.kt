package dev.hamstercage.capture

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CancellationException

/**
 * Repeat a failed enqueue once before starting registration. UPDATE uses the same work name,
 * including when a timed-out enqueue actually committed. Persistent scheduler errors are
 * reported by the caller and must not disable otherwise functioning geofences.
 */
internal fun ensureRecoveryScheduled(enqueue: () -> Unit) {
    try { enqueue() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { enqueue() }
}

/** Starting the process does not establish successful platform registration. */
internal fun needsRegistrationRepair(initialized: Boolean, live: RegistrationStatus, ledger: CoverageLedger,
    zone: ZoneId) =
    !initialized || live != RegistrationStatus.ACTIVE ||
        ledger.registration != RegistrationStatus.ACTIVE || ledger.outageStartedAt != null || ledger.policyZoneId != zone

internal fun retainWeekdayWork(monitoring: Boolean, ready: Boolean, status: RegistrationStatus) =
    monitoring && ready && status != RegistrationStatus.NO_OFFICES &&
        status != RegistrationStatus.NEEDS_SETUP && status != RegistrationStatus.DISABLED

/** Persist REGISTERING before changing fences. A leftover marker means a prior attempt was interrupted. */
internal fun CoverageLedger.beginRefresh(now: Instant, zone: ZoneId): CoverageLedger {
    val prior = if (registration == RegistrationStatus.REGISTERING) outage(now, zone) else this
    return prior.copy(registration = RegistrationStatus.REGISTERING)
}

enum class WeekdayOutcome(private val transient: Boolean = false) {
    STARTED, STORAGE_UNAVAILABLE(true), PREREQUISITES_MISSING, REGISTRATION_FAILED(true),
    FIX_UNAVAILABLE(true), CHECK_FAILED(true), CHANGED, STALE(true), UNCERTAIN, CONFIRMED, OUTSIDE;

    // WorkManager resets the attempt count after completing a periodic run.
    internal fun retry(attempt: Int) = transient && attempt in 0..1
}

data class WeekdayCheck(val at: Instant, val attempt: Int, val outcome: WeekdayOutcome)

/** Health diagnostics only. No coordinates, identifiers, location samples or error strings. */
internal object WeekdayCheckLog {
    const val LIMIT = 2000
    val retention: Duration = Duration.ofDays(30)

    fun decode(text: String?): List<WeekdayCheck> = text.orEmpty().lineSequence().mapNotNull { row ->
        val parts = row.split(',')
        if (parts.size != 3) return@mapNotNull null
        val at = parts[0].toLongOrNull() ?: return@mapNotNull null
        val attempt = parts[1].toIntOrNull()?.takeIf { it in 0..2 } ?: return@mapNotNull null
        val outcome = WeekdayOutcome.values().firstOrNull { it.name == parts[2] } ?: return@mapNotNull null
        WeekdayCheck(Instant.ofEpochMilli(at), attempt, outcome)
    }.toList()

    fun update(text: String?, entry: WeekdayCheck): String {
        val cutoff = entry.at.minus(retention)
        val retained = decode(text).filter { it.at >= cutoff && it.at <= entry.at &&
            !(it.at == entry.at && it.attempt == entry.attempt) }
        return (retained + entry).takeLast(LIMIT).joinToString("\n") {
            "${it.at.toEpochMilli()},${it.attempt},${it.outcome.name}"
        }
    }
}
