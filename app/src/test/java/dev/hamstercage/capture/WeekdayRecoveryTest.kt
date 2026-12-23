package dev.hamstercage.capture

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class WeekdayRecoveryTest {
    private val now = Instant.parse("2026-03-09T11:00:00Z")
    private val zone = ZoneId.of("America/New_York")

    @Test fun transientEnqueueFailureIsRetriedBeforeAnInterruptedRefresh() {
        var calls = 0
        var queued = false
        ensureRecoveryScheduled {
            if (++calls == 1) throw java.util.concurrent.TimeoutException()
            queued = true
        }
        val interrupted = CoverageLedger().registrationSucceeded(now, zone, true).beginRefresh(now, zone)
        assertEquals(2, calls)
        assertTrue(queued && needsRegistrationRepair(true, RegistrationStatus.ACTIVE, interrupted, zone))
    }

    @Test fun permanentEnqueueFailureIsBoundedAndCancellationIsPropagated() {
        var calls = 0
        try {
            ensureRecoveryScheduled { calls++; error("unavailable") }
            fail("The caller must be able to report exhaustion")
        } catch (_: IllegalStateException) { assertEquals(2, calls) }
        calls = 0
        try {
            ensureRecoveryScheduled { calls++; throw java.util.concurrent.CancellationException() }
            fail("Expected cancellation")
        } catch (_: java.util.concurrent.CancellationException) { assertEquals(1, calls) }
    }

    @Test fun interruptedOrFailedRegistrationIsRetriedEvenAfterProcessInitialization() {
        val healthy = CoverageLedger().registrationSucceeded(now, zone, true)
        assertFalse(needsRegistrationRepair(true, RegistrationStatus.ACTIVE, healthy, zone))
        assertTrue(needsRegistrationRepair(true, RegistrationStatus.ACTIVE, healthy, ZoneId.of("UTC")))
        assertTrue(needsRegistrationRepair(false, RegistrationStatus.ACTIVE, healthy, zone))
        assertTrue(needsRegistrationRepair(true, RegistrationStatus.REGISTERING, healthy, zone))
        assertTrue(needsRegistrationRepair(true, RegistrationStatus.FAILED, healthy, zone))
        assertTrue(needsRegistrationRepair(true, RegistrationStatus.ACTIVE, healthy.outage(now, zone), zone))
    }

    @Test fun interruptedRefreshSurvivingTokenDoesNotCertifyGap() {
        val healthy = CoverageLedger().registrationSucceeded(now, zone, true).observed(now)
        val partial = healthy.beginRefresh(now.plusSeconds(60), zone)
        val later = now.plusSeconds(86400)
        val recovered = partial.processStarted(later, zone, ProcessContinuity.SURVIVED)
            .beginRefresh(later, zone).registrationSucceeded(later, zone, true)
        assertEquals(later, recovered.recoveryBoundaryAt)
        assertFalse(recovered.presenceConfirmed(later, zone))
        assertTrue(later.atZone(zone).toLocalDate() in recovered.unreviewedUnknownDates)
        val ordinary = healthy.beginRefresh(now, zone).registrationSucceeded(now.plusSeconds(60), zone, true)
        assertTrue(ordinary.presenceConfirmed(now.plusSeconds(60), zone))
    }

    @Test fun registrationFailureKeepsRecurringOpportunityWhileOptOutAndMissingSetupStopIt() {
        assertTrue(retainWeekdayWork(true, true, RegistrationStatus.FAILED))
        assertTrue(retainWeekdayWork(true, true, RegistrationStatus.ACTIVE))
        assertFalse(retainWeekdayWork(false, true, RegistrationStatus.FAILED))
        assertFalse(retainWeekdayWork(true, false, RegistrationStatus.FAILED))
        for (terminal in listOf(RegistrationStatus.NO_OFFICES, RegistrationStatus.DISABLED,
            RegistrationStatus.NEEDS_SETUP)) assertFalse(retainWeekdayWork(true, true, terminal))
    }

    @Test fun onlyTransientFailuresRetryWithinBoundedAttemptBudget() {
        for (status in listOf(WeekdayOutcome.REGISTRATION_FAILED, WeekdayOutcome.STORAGE_UNAVAILABLE,
                WeekdayOutcome.FIX_UNAVAILABLE, WeekdayOutcome.STALE, WeekdayOutcome.CHECK_FAILED)) {
            assertTrue(status.retry(0))
            assertTrue(status.retry(1))
            assertFalse(status.retry(2))
        }
        for (status in listOf(WeekdayOutcome.PREREQUISITES_MISSING, WeekdayOutcome.CHANGED,
                WeekdayOutcome.UNCERTAIN, WeekdayOutcome.CONFIRMED, WeekdayOutcome.STARTED)) {
            assertFalse(status.retry(0))
        }
    }

    @Test fun partialAttemptSurvivesDeathAndFinishedAttemptReplacesIt() {
        val pending = WeekdayCheck(now, 0, WeekdayOutcome.STARTED)
        val text = WeekdayCheckLog.update(null, pending)
        assertEquals(listOf(pending), WeekdayCheckLog.decode(text))
        val failed = pending.copy(outcome = WeekdayOutcome.REGISTRATION_FAILED)
        val retry = WeekdayCheck(now.plusSeconds(60), 1, WeekdayOutcome.CONFIRMED)
        val stored = WeekdayCheckLog.update(WeekdayCheckLog.update(text, failed), retry)
        assertEquals(listOf(failed, retry), WeekdayCheckLog.decode(stored + "\n999,0,secret\n42,3,CHECK_FAILED"))
    }

    @Test fun retentionPrunesOldRecordsAndCapsSize() {
        val old = WeekdayCheck(now.minusSeconds(31 * 86400L), 0, WeekdayOutcome.STARTED)
        val current = WeekdayCheck(now, 0, WeekdayOutcome.CONFIRMED)
        assertEquals(listOf(current), WeekdayCheckLog.decode(WeekdayCheckLog.update(
            WeekdayCheckLog.update(null, old), current)))
        val rows = (1..2500).joinToString("\n") { "${now.toEpochMilli() - it},0,STARTED" }
        assertEquals(WeekdayCheckLog.LIMIT, WeekdayCheckLog.decode(WeekdayCheckLog.update(rows, current)).size)
    }
}
