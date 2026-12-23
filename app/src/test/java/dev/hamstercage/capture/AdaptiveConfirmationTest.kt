package dev.hamstercage.capture

import dev.hamstercage.data.AppSnapshot
import dev.hamstercage.data.RecordedEvent
import dev.hamstercage.data.PRESENCE_CORROBORATION
import dev.hamstercage.data.EXIT_VERIFY_INSIDE
import dev.hamstercage.data.EXIT_VERIFY_OUTSIDE
import dev.hamstercage.data.newlyRejectedExitIds
import dev.hamstercage.data.exitVerificationState
import dev.hamstercage.domain.Office
import dev.hamstercage.domain.Policy
import dev.hamstercage.domain.RawEvent
import dev.hamstercage.domain.Transition
import dev.hamstercage.location.LocationSetup
import java.time.Instant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class AdaptiveConfirmationTest {
    private val at = Instant.parse("2026-09-25T15:00:00Z")
    private fun event(id: String, office: String, type: Transition, second: Long = 0,
        source: String = "PLAY_SERVICES_GEOFENCE") = RecordedEvent(
            RawEvent(id, office, type, at.plusSeconds(second)), at.plusSeconds(second), source = source)

    @Test fun latestRawCandidateCanBeConfirmedButDelayedOrOtherOfficeEventSupersedesIt() {
        val exit = event("exit", "a", Transition.EXIT)
        assertTrue(confirmableCandidate(listOf(exit), "exit", "a"))
        assertFalse(confirmableCandidate(listOf(exit, event("return", "a", Transition.ENTER, 1)), "exit", "a"))
        assertFalse(confirmableCandidate(listOf(exit, event("other", "b", Transition.ENTER, 1)), "exit", "a"))
        assertFalse(confirmableCandidate(listOf(exit, event("old", "a", Transition.ENTER, -1)), "old", "a"))
        assertFalse(confirmableCandidate(listOf(exit), "missing", "a"))
        assertFalse(confirmableCandidate(listOf(event("fix", "a", Transition.PRESENCE,
            source = "ADAPTIVE_LOCATION_CONFIRMATION")), "fix", "a"))
    }

    @Test fun oneMultiOfficeDeliverySelectsOneJobAndOneFixCanReconcileWholeBatch() {
        val a = event("a-enter", "a", Transition.ENTER)
        val b = event("b-enter", "b", Transition.ENTER)
        val snapshot = AppSnapshot(listOf(Office("a", "A", 0.0, 0.0),
            Office("b", "B", 1.0, 1.0)), listOf(a, b), emptyList(), emptyList(), Policy())
        val selected = AdaptiveConfirmation.selectDelivery(listOf(a, b), setOf(a.event.id, b.event.id), snapshot)!!
        assertEquals(2, selected.events.size)
        assertEquals(listOf(a, b), AdaptiveConfirmation.batch(snapshot.eventEvidence,
            selected.representative.event.id, selected.events.map { it.event.officeId }))
        var next = 0
        val facts = adaptiveFacts(selected.events.map { it.event.officeId }, "b", at.plusSeconds(60),
            at.plusSeconds(65), 12f) { "fix-${++next}" }
        assertEquals(listOf("a" to Transition.ABSENCE, "b" to Transition.PRESENCE),
            facts.map { it.event.officeId to it.event.transition })
    }

    @Test fun disabledOfficeInSameDeliveryDoesNotCancelEligibleOfficeCheck() {
        val active = event("a-enter", "a", Transition.ENTER)
        val disabled = event("b-enter", "b", Transition.ENTER)
        val snapshot = AppSnapshot(listOf(Office("a", "A", 0.0, 0.0),
            Office("b", "B", 1.0, 1.0, enabled = false)),
            listOf(active, disabled), emptyList(), emptyList(), Policy())
        val selected = AdaptiveConfirmation.selectDelivery(listOf(active, disabled),
            setOf(active.event.id, disabled.event.id), snapshot)!!
        assertEquals(listOf("a"), selected.events.map { it.event.officeId })
        val candidate = AdaptiveConfirmation.Candidate(active.event.id, "a", 7,
            AdaptiveConfirmation.fingerprint(mapOf("a" to 1L)), listOf("a"))
        val batch = eligibleAdaptiveBatch(snapshot, candidate, mapOf("a" to 1L), 7, true, true,
            LocationSetup(true, true, true, true, true),
            CoverageLedger(registration = RegistrationStatus.ACTIVE))
        assertEquals(listOf(active), batch)
    }

    @Test fun workerGateRejectsNewerEventEditOptOutPermissionLossAndReset() {
        val a = event("a-exit", "a", Transition.EXIT)
        val b = event("b-exit", "b", Transition.EXIT)
        val offices = listOf(Office("a", "A", 0.0, 0.0), Office("b", "B", 1.0, 1.0))
        val snapshot = AppSnapshot(offices, listOf(a, b), emptyList(), emptyList(), Policy())
        val versions = mapOf("a" to 1L, "b" to 1L)
        val candidate = AdaptiveConfirmation.Candidate("b-exit", "b", 7,
            AdaptiveConfirmation.fingerprint(versions), listOf("a", "b"))
        val setup = LocationSetup(true, true, true, true, true)
        val coverage = CoverageLedger(registration = RegistrationStatus.ACTIVE)
        fun eligible(state: AppSnapshot = snapshot, saved: Map<String, Long> = versions,
            generation: Long = 7, enabled: Boolean = true, location: LocationSetup = setup,
            ledger: CoverageLedger = coverage) = eligibleAdaptiveBatch(state, candidate,
            saved, generation, enabled, true, location, ledger)
        assertEquals(2, eligible()!!.size)
        assertEquals(null, eligible(generation = 8))
        assertEquals(null, eligibleAdaptiveBatch(snapshot, candidate, versions, 7, true,
            false, setup, coverage))
        assertEquals(null, eligible(saved = versions + ("a" to 2L)))
        assertEquals(null, eligible(enabled = false))
        assertEquals(null, eligible(location = setup.copy(fineLocation = false)))
        assertEquals(null, eligible(ledger = coverage.copy(registration = RegistrationStatus.FAILED)))
        assertEquals(null, eligible(state = snapshot.copy(offices = listOf(offices[0].copy(enabled = false), offices[1]))))
        assertEquals(null, eligible(state = snapshot.copy(eventEvidence = snapshot.eventEvidence +
            event("newer", "a", Transition.ENTER, 1))))
    }

    @Test fun adaptiveFixCannotClassifyAnOfficeChangedWhileLocationWasRequested() {
        val a = Office("a", "A", 0.0, 0.0)
        val b = Office("b", "B", 1.0, 1.0)
        val initial = listOf(a, b)
        val versions = mapOf("a" to 1L, "b" to 1L)
        assertTrue(sameAdaptiveOfficeConfiguration(initial, versions, initial, versions))
        assertFalse(sameAdaptiveOfficeConfiguration(initial, versions, initial + Office("c", "C", 2.0, 2.0),
            versions + ("c" to 1L)))
        assertFalse(sameAdaptiveOfficeConfiguration(initial, versions, listOf(a, b.copy(radiusMeters = 250f)),
            versions + ("b" to 2L)))
        assertFalse(sameAdaptiveOfficeConfiguration(initial, versions, initial, versions + ("b" to 2L)))
    }

    @Test fun lateOutsideFixAfterSettledExitDoesNotClaimAnObservationWasWritten() {
        val office = Office("a", "A", 0.0, 0.0)
        val facts = listOf(event("enter", "a", Transition.ENTER, -3600),
            event("exit", "a", Transition.EXIT),
            event("outside-1", "a", Transition.ABSENCE, 60, EXIT_VERIFY_OUTSIDE),
            event("outside-2", "a", Transition.ABSENCE, 120, EXIT_VERIFY_OUTSIDE))
        val snapshot = AppSnapshot(listOf(office), facts, emptyList(), emptyList(), Policy())
        val late = at.plusSeconds(7200)
        val recovery = reconciliationFacts(snapshot, CoverageLedger(), late, late.minusSeconds(5), null)
        assertTrue(recovery.isEmpty())
        assertEquals(BoundaryCheckOutcome.SETTLED_BEFORE_FIX, adaptiveRecordedOutcome(recovery, null))
    }

    @Test fun approximateLocationLocationOffAndOptOutCannotRequestFix() {
        val ready = LocationSetup(true, true, true, true, true)
        assertTrue(canRequestAdaptiveFix(ready, true, true, RegistrationStatus.ACTIVE))
        assertFalse(canRequestAdaptiveFix(ready.copy(fineLocation = false), true, true, RegistrationStatus.ACTIVE))
        assertFalse(canRequestAdaptiveFix(ready.copy(locationEnabled = false), true, true, RegistrationStatus.ACTIVE))
        assertFalse(canRequestAdaptiveFix(ready.copy(backgroundLocation = false), true, true, RegistrationStatus.ACTIVE))
        assertFalse(canRequestAdaptiveFix(ready, false, true, RegistrationStatus.ACTIVE))
        assertFalse(canRequestAdaptiveFix(ready, true, false, RegistrationStatus.ACTIVE))
        assertFalse(canRequestAdaptiveFix(ready, true, true, RegistrationStatus.FAILED))
    }

    @Test fun confirmationFactsUseObservedFixTimeAndPreserveCrossOfficeMeaning() {
        var next = 0
        val inside = adaptiveFacts("a", "a", at, at.plusSeconds(8), 18f) { "id-${++next}" }
        assertEquals(listOf(Transition.PRESENCE), inside.map { it.event.transition })
        assertEquals(at, inside.single().event.at)
        assertEquals(at, inside.single().observedLocationAt)
        assertEquals(at.plusSeconds(8), inside.single().receivedAt)
        assertEquals(18f, inside.single().accuracyMeters!!, 0f)
        val moved = adaptiveFacts("a", "b", at, at.plusSeconds(8), 12f) { "id-${++next}" }
        assertEquals(listOf("a" to Transition.ABSENCE, "b" to Transition.PRESENCE),
            moved.map { it.event.officeId to it.event.transition })
        assertEquals(listOf(Transition.ABSENCE), adaptiveFacts("a", null, at, at.plusSeconds(8), 12f) { "id-${++next}" }
            .map { it.event.transition })
    }

    @Test fun exitSamplesPreserveAccuracyAndDoNotSupersedeTheirOwnCandidate() {
        val original = event("exit", "a", Transition.EXIT)
        var next = 0
        val inside = exitVerificationFacts(listOf("a"), "a", at.plusSeconds(60),
            at.plusSeconds(62), 18f) { "fix-${++next}" }.single()
        val outside = exitVerificationFacts(listOf("a"), null, at.plusSeconds(120),
            at.plusSeconds(122), 12f) { "fix-${++next}" }.single()
        assertEquals(EXIT_VERIFY_INSIDE, inside.source)
        assertEquals(EXIT_VERIFY_OUTSIDE, outside.source)
        assertEquals(Transition.PRESENCE, inside.event.transition)
        assertEquals(Transition.ABSENCE, outside.event.transition)
        assertEquals(18f, inside.accuracyMeters!!, 0f)
        assertTrue(confirmableCandidate(listOf(original, inside, outside), "exit", "a"))
        // A routine inside fix inside the window is one of the EXIT's samples, as in
        // exitVerificationState; it must not stop the remaining checks.
        assertTrue(confirmableCandidate(listOf(original, event("early", "a", Transition.PRESENCE,
            30, "BACKGROUND_LOCATION_RECONCILIATION")), "exit", "a"))
        assertFalse(confirmableCandidate(listOf(original, inside, outside,
            event("new-enter", "a", Transition.ENTER, 180)), "exit", "a"))
        val moved = exitVerificationFacts(listOf("a"), "b", at.plusSeconds(180),
            at.plusSeconds(182), 12f) { "move-${++next}" }
        assertEquals(listOf("a" to Transition.ABSENCE, "b" to Transition.PRESENCE),
            moved.map { it.event.officeId to it.event.transition })
    }

    private val workerOffices = listOf(Office("a", "A", 0.0, 0.0), Office("b", "B", 1.0, 1.0))
    private val workerVersions = mapOf("a" to 1L)
    private val workerCandidate = AdaptiveConfirmation.Candidate("exit", "a", 7,
        AdaptiveConfirmation.fingerprint(workerVersions), listOf("a"), bounded = true)
    private fun workerEligible(facts: List<RecordedEvent>) = eligibleAdaptiveBatch(
        AppSnapshot(workerOffices, facts, emptyList(), emptyList(), Policy()), workerCandidate,
        workerVersions, 7, true, true, LocationSetup(true, true, true, true, true),
        CoverageLedger(registration = RegistrationStatus.ACTIVE))
    /** The two pure gates resyncIfUnresolved applies before re-arming the platform. */
    private fun finalReArm(facts: List<RecordedEvent>, now: Instant): List<String> =
        if (!confirmableCandidate(facts, "exit", "a")) emptyList()
        else unresolvedExitOfficeIds(facts, AdaptiveConfirmation.batch(facts, "exit", listOf("a")), now)
    private val arrived = event("arrived", "a", Transition.ENTER, -3600)
    private val phantom = event("exit", "a", Transition.EXIT)
    /** What one reconciliation run writes when it finds the user inside A: PRESENCE plus B's ABSENCE. */
    private fun routineInside(second: Long, tag: String = "routine") = listOf(
        event(tag, "a", Transition.PRESENCE, second, "BACKGROUND_LOCATION_RECONCILIATION"),
        event("$tag-not-b", "b", Transition.ABSENCE, second, "BACKGROUND_LOCATION_RECONCILIATION"))
    private fun sample(second: Long, inside: Boolean = true) = event("check-$second", "a",
        if (inside) Transition.PRESENCE else Transition.ABSENCE, second,
        if (inside) EXIT_VERIFY_INSIDE else EXIT_VERIFY_OUTSIDE)

    @Test fun routineInsideFixKeepsScheduledChecksEligibleUntilTheyRejectPhantomExit() {
        // EXIT, then a routine inside fix (with its companion ABSENCE for B) at +30 s.
        var facts = listOf(arrived, phantom) + routineInside(30)
        assertEquals(setOf("exit"), exitVerificationState(facts, at.plusSeconds(31)).candidateIds)
        assertEquals(listOf(phantom), workerEligible(facts))
        // Each scheduled sample still passes the worker gate while the EXIT is undecided.
        for (second in listOf(90L, 150L, 210L)) {
            facts = facts + sample(second)
            assertEquals("after +$second s", listOf(phantom), workerEligible(facts))
            assertEquals("after +$second s", setOf("exit"),
                exitVerificationState(facts, at.plusSeconds(second)).candidateIds)
        }
        // The final sample completes four minutes of continuous inside evidence.
        val before = exitVerificationState(facts, at.plusSeconds(270))
        facts = facts + sample(270)
        val after = exitVerificationState(facts, at.plusSeconds(270))
        assertEquals(setOf("exit"), newlyRejectedExitIds(before, after))
        assertEquals(setOf("routine"), after.rejectingRoutinePresenceIds)
        // Rejected: no unresolved re-arm, and the derived visit is continuous.
        assertEquals(emptyList<String>(), finalReArm(facts, at.plusSeconds(300)))
        val derived = AppSnapshot(workerOffices, facts, emptyList(), emptyList(), Policy()).derive(at.plusSeconds(600))
        assertEquals(1, derived.sessions.count { it.officeId == "a" && it.start != null })
        assertTrue(derived.sessions.single { it.officeId == "a" && it.start != null }.isOpen)
    }

    @Test fun routineInsideFixWithInsufficientChecksStillGetsFinalReArm() {
        // One routine fix and one sample cannot reject the EXIT. It stays undecided, so the
        // final scheduled check must still re-arm the platform rather than skip it.
        val facts = listOf(arrived, phantom) + routineInside(30) + sample(90)
        assertEquals(listOf(phantom), workerEligible(facts))
        val expired = exitVerificationState(facts, at.plusSeconds(400))
        assertTrue("exit" in expired.uncertainIds)
        assertEquals(listOf("a"), finalReArm(facts, at.plusSeconds(270)))
        assertEquals(listOf("a"), finalReArm(facts, at.plusSeconds(400)))
    }

    @Test fun genuineDepartureAndOtherObservationsStillSettleOrSupersedeExit() {
        // Outside checks after an early routine inside fix confirm the departure: the gate
        // stays open but nothing is left unresolved, so there is no re-arm.
        val departed = listOf(arrived, phantom) + routineInside(10) + sample(90, false) + sample(150, false)
        assertTrue(exitVerificationState(departed, at.plusSeconds(400)).let {
            "exit" !in it.candidateIds && "exit" !in it.uncertainIds && "exit" !in it.rejectedIds })
        assertEquals(emptyList<String>(), finalReArm(departed, at.plusSeconds(400)))
        // These all still supersede the EXIT for both worker gates.
        val superseding = mapOf(
            "same-office routine ABSENCE" to event("outside", "a", Transition.ABSENCE, 60,
                "BACKGROUND_LOCATION_RECONCILIATION"),
            "other-office routine PRESENCE" to event("at-b", "b", Transition.PRESENCE, 30,
                "BACKGROUND_LOCATION_RECONCILIATION"),
            "other-office platform ENTER" to event("b-in", "b", Transition.ENTER, 30),
            "newer platform ENTER" to event("back", "a", Transition.ENTER, 40),
            "newer platform EXIT" to event("again", "a", Transition.EXIT, 120),
            "unsafe recovery fix" to event("recovery", "a", Transition.PRESENCE, 30,
                "ADAPTIVE_RECOVERY_CONFIRMATION"),
            "routine fix after window" to event("late", "a", Transition.PRESENCE, 301,
                "BACKGROUND_LOCATION_RECONCILIATION"),
            "routine fix at the EXIT's own time" to RecordedEvent(phantom.event.copy(id = "same",
                transition = Transition.PRESENCE), phantom.receivedAt.plusSeconds(1),
                source = "FOREGROUND_LOCATION_RECONCILIATION"))
        superseding.forEach { (label, fact) ->
            val facts = listOf(arrived, phantom, fact)
            assertFalse(label, confirmableCandidate(facts, "exit", "a"))
            assertEquals(label, null, workerEligible(facts))
            assertEquals(label, emptyList<String>(), finalReArm(facts, at.plusSeconds(400)))
        }
        // A companion ABSENCE alone, for an office the user is not at, does not supersede.
        assertEquals(listOf(phantom), workerEligible(listOf(arrived, phantom,
            event("not-b", "b", Transition.ABSENCE, 30, "BACKGROUND_LOCATION_RECONCILIATION"))))
        // An arrival candidate keeps its old rule: any newer observation supersedes it.
        val enter = event("enter", "a", Transition.ENTER)
        assertFalse(confirmableCandidate(listOf(enter, event("fix", "a", Transition.PRESENCE, 30,
            "BACKGROUND_LOCATION_RECONCILIATION")), "enter", "a"))
    }

    @Test fun fiveExitAttemptsTargetAbsoluteMinuteSpacedTimes() {
        assertEquals(listOf(30L, 90L, 150L, 210L, 270L),
            (1..AdaptiveConfirmation.MAX_EXIT_ATTEMPTS).map {
                AdaptiveConfirmation.delaySeconds(Transition.EXIT, it)
            })
        assertEquals(45L, AdaptiveConfirmation.delaySeconds(Transition.ENTER, 1))
        assertEquals(3, nextExitSlot(at, at.plusSeconds(149)))
        assertEquals(4, nextExitSlot(at, at.plusSeconds(150)))
        assertEquals(null, nextExitSlot(at, at.plusSeconds(271)))
        val candidate = AdaptiveConfirmation.Candidate("exit", "a", 7, "0".repeat(64), listOf("a"))
        assertFalse(lateRecoveryAllowed(candidate))
        assertTrue(lateRecoveryAllowed(candidate.copy(attempt = 5)))
        assertTrue(lateRecoveryAllowed(candidate.copy(bounded = true)))
        assertTrue(lateRecoveryAllowed(candidate.copy(bounded = true, attempt = 3)))
        assertTrue(canRecoverLateFix(candidate.copy(bounded = true, attempt = 5),
            at, at.plusSeconds(301)))
        assertFalse(canRecoverLateFix(candidate.copy(attempt = 3),
            at, at.plusSeconds(220)))
    }

    @Test fun wideExitUsesDeliveryLatencyOnlyForFirstCheck() {
        val offices = listOf(Office("a", "A", 0.0, 0.0, 150f),
            Office("b", "B", 1.0, 1.0, 150f), Office("disabled", "Disabled", 2.0, 2.0, 150f, enabled = false))
        fun exit(id: String, office: String, observed: Instant?, accuracy: Float?) =
            event(id, office, Transition.EXIT).copy(receivedAt = at, observedLocationAt = observed,
                accuracyMeters = accuracy)
        val normal = exit("normal", "a", at.minusSeconds(120), 15f)
        val wide = exit("wide", "b", at.minusSeconds(20), 200f)
        assertEquals(30L, AdaptiveConfirmation.firstExitDelaySeconds(listOf(normal), offices, at))
        assertEquals(10L, AdaptiveConfirmation.firstExitDelaySeconds(listOf(normal, wide), offices, at))
        assertEquals(0L, AdaptiveConfirmation.firstExitDelaySeconds(
            listOf(wide.copy(observedLocationAt = at.minusSeconds(180))), offices, at))
        assertEquals(30L, AdaptiveConfirmation.firstExitDelaySeconds(
            listOf(wide.copy(observedLocationAt = at.plusSeconds(1))), offices, at))
        assertEquals(30L, AdaptiveConfirmation.firstExitDelaySeconds(
            listOf(wide.copy(observedLocationAt = null)), offices, at))
        assertEquals(30L, AdaptiveConfirmation.firstExitDelaySeconds(
            listOf(wide.copy(event = wide.event.copy(officeId = "disabled"))), offices, at))
        assertEquals(0L, AdaptiveConfirmation.firstExitDelaySeconds(
            listOf(wide.copy(observedLocationAt = Instant.MIN)), offices, Instant.MAX))
        assertEquals(listOf(90L, 150L, 210L, 270L), (2..5).map {
            AdaptiveConfirmation.delaySeconds(Transition.EXIT, it) })
    }

    @Test fun oldPreRecoveryVisitGetsFixTimeSplitInsteadOfAdaptiveContinuity() {
        val office = Office("a", "A", 0.0, 0.0)
        val opening = event("in", "a", Transition.ENTER, -3600)
        val exit = event("out", "a", Transition.EXIT)
        val snapshot = AppSnapshot(listOf(office), listOf(opening, exit), emptyList(), emptyList(), Policy())
        val coverage = CoverageLedger(recoveryBoundaryAt = at.minusSeconds(120))
        assertTrue(requiresAdaptiveRecoverySplit(snapshot, coverage, "out", "a", at.plusSeconds(60)))
        val fix = adaptiveFacts("a", "a", at.plusSeconds(60), at.plusSeconds(65), 15f,
            recoveryPresence = true) { "fix" }.single()
        assertEquals("ADAPTIVE_RECOVERY_CONFIRMATION", fix.source)
        val result = snapshot.copy(eventEvidence = snapshot.eventEvidence + fix).derive(at.plusSeconds(600))
        assertEquals(2, result.sessions.size)
        assertEquals(at.plusSeconds(60), result.sessions.last().start)
        assertEquals(at.plusSeconds(360), result.intervals.single().start)
    }

    @Test fun fixInOtherOfficeSplitsItsOldOpenVisitAfterCandidateOfficeEvidence() {
        val a = Office("a", "A", 0.0, 0.0)
        val b = Office("b", "B", 1.0, 1.0)
        val facts = listOf(event("b-old", "b", Transition.ENTER, -3600),
            event("a-in", "a", Transition.ENTER, -1800),
            event("a-out", "a", Transition.EXIT))
        val snapshot = AppSnapshot(listOf(a, b), facts, emptyList(), emptyList(), Policy())
        val coverage = CoverageLedger(recoveryBoundaryAt = at.minusSeconds(120))
        assertTrue(requiresAdaptiveRecoverySplit(snapshot, coverage, "a-out", "b", at.plusSeconds(60)))
        var next = 0
        val fix = adaptiveFacts("a", "b", at.plusSeconds(60), at.plusSeconds(65), 12f,
            recoveryPresence = true) { "fix-${++next}" }
        val result = snapshot.copy(eventEvidence = facts + fix).derive(at.plusSeconds(600))
        assertEquals(at.plusSeconds(60), result.sessions.single { it.id == "session:fix-2" }.start)
        assertEquals(0.0, result.intervals.filter { "session:b-old" in it.sessionIds }.sumOf { it.minutes }, 0.0)
    }

    @Test fun exitVerificationFixInOtherOfficeSplitsUnsafeOldVisit() {
        val a = Office("a", "A", 0.0, 0.0)
        val b = Office("b", "B", 1.0, 1.0)
        val facts = listOf(event("b-old", "b", Transition.ENTER, -3600),
            event("a-in", "a", Transition.ENTER, -1800),
            event("a-out", "a", Transition.EXIT))
        val snapshot = AppSnapshot(listOf(a, b), facts, emptyList(), emptyList(), Policy())
        val coverage = CoverageLedger(recoveryBoundaryAt = at.minusSeconds(120))
        assertTrue(requiresAdaptiveRecoverySplit(snapshot, coverage, "a-out", "b", at.plusSeconds(60)))
        var next = 0
        val fix = exitVerificationFacts(listOf("a"), "b", at.plusSeconds(60),
            at.plusSeconds(65), 12f, recoveryPresence = true) { "fix-${++next}" }
        assertEquals("ADAPTIVE_RECOVERY_CONFIRMATION", fix.last().source)
        val result = snapshot.copy(eventEvidence = facts + fix).derive(at.plusSeconds(600))
        assertEquals(at.plusSeconds(60), result.sessions.single { it.id == "session:fix-2" }.start)
        assertEquals(0.0, result.intervals.filter { "session:b-old" in it.sessionIds }.sumOf { it.minutes }, 0.0)
    }

    @Test fun delayedExitInsideFixIsNotARecoverySplitWhileCoverageIsHealthy() {
        val office = Office("a", "A", 0.0, 0.0)
        val enter = event("enter", "a", Transition.ENTER, -7200)
        // Delivered three minutes after its observation, within documented platform latency.
        val exit = RecordedEvent(RawEvent("exit", "a", Transition.EXIT, at), at.plusSeconds(180))
        val snapshot = AppSnapshot(listOf(office), listOf(enter, exit), emptyList(), emptyList(), Policy())
        val zone = java.time.ZoneId.of("America/New_York")
        val healthy = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
        var next = 0
        val facts = exitVerificationFactsFor(snapshot, healthy, listOf(exit), "exit", "a",
            at.plusSeconds(240), at.plusSeconds(245), 12f) { "fix-${++next}" }
        assertEquals(listOf(EXIT_VERIFY_INSIDE), facts.map { it.source })
        val derived = snapshot.copy(eventEvidence = snapshot.eventEvidence + facts).derive(at.plusSeconds(900))
        // The observed ENTER-to-EXIT visit keeps its credit (115 minutes after arrival grace).
        assertEquals(enter.event.at.plusSeconds(300), derived.intervals.first().start)
        assertTrue(derived.intervals.first().end >= exit.event.at)
        // A genuine outage after the visit opened still makes the same fix an unsafe recovery.
        val outage = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
            .outage(at.minusSeconds(3600), zone).registrationSucceeded(at.minusSeconds(3000), zone, true)
        val recovered = exitVerificationFactsFor(snapshot, outage, listOf(exit), "exit", "a",
            at.plusSeconds(240), at.plusSeconds(245), 12f) { "fix-${++next}" }
        assertEquals(listOf("ADAPTIVE_RECOVERY_CONFIRMATION"), recovered.map { it.source })
    }

    @Test fun continuityControlsRecoveryMarkingWithoutDiscardingEarlierInsideCredit() {
        val zone = java.time.ZoneId.of("America/New_York")
        val office = Office("a", "A", 0.0, 0.0)
        val enter = event("enter", "a", Transition.ENTER, -7200)
        val check = event("check", "a", Transition.PRESENCE, -3600,
            PRESENCE_CORROBORATION)
        val exit = event("exit", "a", Transition.EXIT)
        val original = listOf(enter, check, exit)
        val snapshot = AppSnapshot(listOf(office), original, emptyList(), emptyList(), Policy(zoneId = zone))
        val healthy = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
            .observed(check.event.at)
        for (continuity in ProcessContinuity.entries) {
            val started = healthy.processStarted(at.plusSeconds(300), zone, continuity)
            val registered = started.registrationSucceeded(at.plusSeconds(301), zone, true)
            val recovery = requiresAdaptiveRecoverySplit(snapshot, registered, "exit", "a", at.plusSeconds(600))
            assertEquals(continuity != ProcessContinuity.SURVIVED, recovery)
            val fix = adaptiveFacts("a", "a", at.plusSeconds(600), at.plusSeconds(601), 12f,
                recoveryPresence = recovery) { "fix-${continuity.name}" }.single()
            val result = snapshot.copy(eventEvidence = original + fix).derive(at.plusSeconds(1200))
            val oldCredit = result.intervals.single { "session:enter" in it.sessionIds }
            assertEquals(enter.event.at.plusSeconds(300), oldCredit.start)
            assertEquals(if (recovery) check.event.at else exit.event.at, oldCredit.end)
            if (recovery) {
                assertTrue(dev.hamstercage.domain.ReviewReason.UNCONFIRMED_GAP in
                    result.sessions.single { it.id == "session:enter" }.reviewReasons)
                assertTrue(result.intervals.none { it.start < fix.event.at && it.end > check.event.at })
            }
        }
    }

    @Test fun onlyTheFirstUnsafeRecoverySampleSplitsTheOldVisit() {
        val office = Office("a", "A", 0.0, 0.0)
        val enter = event("enter", "a", Transition.ENTER, -7200)
        val exit = RecordedEvent(RawEvent("exit", "a", Transition.EXIT, at), at.plusSeconds(10))
        val zone = java.time.ZoneId.of("America/New_York")
        // An outage after the visit opened makes the first inside sample an unsafe recovery.
        val outage = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
            .outage(at.minusSeconds(3600), zone).registrationSucceeded(at.minusSeconds(3000), zone, true)
        val base = AppSnapshot(listOf(office), listOf(enter, exit), emptyList(), emptyList(), Policy())
        var next = 0
        val first = exitVerificationFactsFor(base, outage, listOf(exit), "exit", "a",
            at.plusSeconds(40), at.plusSeconds(45), 12f) { "fix-${++next}" }
        assertEquals(listOf("ADAPTIVE_RECOVERY_CONFIRMATION"), first.map { it.source })
        val afterFirst = base.copy(eventEvidence = base.eventEvidence + first)
        val second = exitVerificationFactsFor(afterFirst, outage, listOf(exit), "exit", "a",
            at.plusSeconds(100), at.plusSeconds(105), 12f) { "fix-${++next}" }
        assertEquals(listOf(EXIT_VERIFY_INSIDE), second.map { it.source })
        // One split, then one continuing fix-time visit with a single arrival grace.
        val derived = afterFirst.copy(eventEvidence = afterFirst.eventEvidence + second).derive(at.plusSeconds(600))
        assertEquals(first.single().event.at, derived.sessions.last().start)
    }

    @Test fun otherOfficeAbsenceDoesNotForceAdaptiveRecoverySplit() {
        // A routine check found the user inside A and recorded an ABSENCE for B. A later
        // adaptive fix at A must not treat that ABSENCE as a visit to B and split A's visit.
        val a = Office("a", "A", 0.0, 0.0)
        val b = Office("b", "B", 1.0, 1.0)
        val facts = listOf(event("a-in", "a", Transition.ENTER, -300),
            event("not-b", "b", Transition.ABSENCE, -299, "BACKGROUND_LOCATION_RECONCILIATION"),
            event("a-out", "a", Transition.EXIT))
        val snapshot = AppSnapshot(listOf(a, b), facts, emptyList(), emptyList(), Policy())
        val coverage = CoverageLedger(recoveryBoundaryAt = at.minusSeconds(3600))
        assertFalse(requiresAdaptiveRecoverySplit(snapshot, coverage, "a-out", "a", at.plusSeconds(30)))
        // An actual observation at B within the visit still requires the split.
        val visitedB = snapshot.copy(eventEvidence = facts + event("b-in", "b", Transition.ENTER, -200))
        assertTrue(requiresAdaptiveRecoverySplit(visitedB, coverage, "a-out", "a", at.plusSeconds(30)))
    }

    @Test fun visitObservedEntirelyBeforeAnOutageKeepsItsCredit() {
        // Issue #113's example on the production path: ENTER and inside check after the last
        // recovery, an EXIT delivered while healthy (so the next outage begins at it), then an
        // inconclusive restart and an EXIT verification fix inside the five-minute window.
        val zone = java.time.ZoneId.of("America/New_York")
        val office = Office("a", "A", 0.0, 0.0)
        val enter = event("enter", "a", Transition.ENTER, -7200)
        val check = event("check", "a", Transition.PRESENCE, -3600, PRESENCE_CORROBORATION)
        val exit = event("exit", "a", Transition.EXIT)
        val snapshot = AppSnapshot(listOf(office), listOf(enter, check, exit), emptyList(), emptyList(),
            Policy(zoneId = zone))
        val healthy = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
            .observed(check.event.at).observed(exit.event.at)
        val ledger = healthy.processStarted(at.plusSeconds(60), zone, ProcessContinuity.UNKNOWN)
            .registrationSucceeded(at.plusSeconds(61), zone, true)
        assertFalse(requiresAdaptiveRecoverySplit(snapshot, ledger, "exit", "a", at.plusSeconds(90)))
        var next = 0
        val sample = exitVerificationFactsFor(snapshot, ledger, listOf(exit), "exit", "a",
            at.plusSeconds(90), at.plusSeconds(95), 12f) { "fix-${++next}" }
        assertEquals(listOf(EXIT_VERIFY_INSIDE), sample.map { it.source })
        val result = snapshot.copy(eventEvidence = snapshot.eventEvidence + sample).derive(at.plusSeconds(1200))
        val old = result.intervals.single { "session:enter" in it.sessionIds }
        assertEquals(enter.event.at.plusSeconds(300), old.start)
        assertEquals(exit.event.at, old.end)
        // A visit that also spans an earlier outage is not exempt, even though its EXIT came
        // before the latest outage began.
        val earlier = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
            .observed(at.minusSeconds(6000))
            .processStarted(at.minusSeconds(5000), zone, ProcessContinuity.LOST)
            .registrationSucceeded(at.minusSeconds(4900), zone, true)
            .observed(check.event.at).observed(exit.event.at)
            .processStarted(at.plusSeconds(60), zone, ProcessContinuity.UNKNOWN)
            .registrationSucceeded(at.plusSeconds(61), zone, true)
        assertTrue(requiresAdaptiveRecoverySplit(snapshot, earlier, "exit", "a", at.plusSeconds(90)))
        // If the EXIT came after the last healthy observation, the visit still splits.
        val laterExit = CoverageLedger().registrationSucceeded(at.minusSeconds(8000), zone, true)
            .observed(check.event.at)
            .processStarted(at.plusSeconds(60), zone, ProcessContinuity.UNKNOWN)
            .registrationSucceeded(at.plusSeconds(61), zone, true)
        assertTrue(requiresAdaptiveRecoverySplit(snapshot, laterExit, "exit", "a", at.plusSeconds(90)))
    }
}
