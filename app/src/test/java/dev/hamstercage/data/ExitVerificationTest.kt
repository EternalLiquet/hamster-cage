package dev.hamstercage.data

import dev.hamstercage.domain.Office
import dev.hamstercage.domain.Policy
import dev.hamstercage.domain.RawEvent
import dev.hamstercage.domain.ReviewReason
import dev.hamstercage.domain.Transition
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class ExitVerificationTest {
    private val zero = Instant.parse("2030-01-07T13:00:00Z")
    private val office = Office("a", "Synthetic office", 0.0, 0.0)
    private fun fact(id: String, transition: Transition, minute: Long,
        source: String = "PLAY_SERVICES_GEOFENCE") = RecordedEvent(
            RawEvent(id, "a", transition, zero.plusSeconds(minute * 60)),
            zero.plusSeconds(minute * 60), source = source,
            accuracyMeters = if (source == "PLAY_SERVICES_GEOFENCE") null else 15f)
    private val enter = fact("enter", Transition.ENTER, 0)
    private val exit = fact("exit", Transition.EXIT, 120)

    @Test fun repeatedCachedInsideFixCannotSupplyFourIndependentSamples() {
        val repeated = (1..4).map { fact("repeat-$it", Transition.PRESENCE, 124, EXIT_VERIFY_INSIDE) }
        val result = state(listOf(enter, exit) + repeated, 126)
        assertTrue(result.first.rejectedExitIds.isEmpty())
        assertEquals(setOf("exit"), result.first.unconfirmedExitIds)
    }

    @Test fun impreciseExitNeedsIndependentDecisiveEvidence() {
        val imprecise = exit.copy(accuracyMeters = office.radiusMeters + 80f)
        assertTrue(oversizedExitAccuracy(imprecise, office))
        assertFalse(oversizedExitAccuracy(exit, office))
        assertFalse(oversizedExitAccuracy(imprecise.copy(accuracyMeters = office.radiusMeters), office))
        val pending = state(listOf(enter, imprecise), 123)
        assertEquals(setOf("exit"), pending.first.candidateExitIds)
        assertEquals(exit.event.at, pending.second.intervals.single().end)
        val singleInside = fact("inside", Transition.PRESENCE, 121, EXIT_VERIFY_INSIDE)
        val ambiguous = state(listOf(enter, imprecise, singleInside), 126)
        assertTrue(ambiguous.first.rejectedExitIds.isEmpty())
        assertTrue(ambiguous.second.reviews.any { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })

        val confirmed = state(listOf(enter, imprecise,
            fact("outside-1", Transition.ABSENCE, 121, EXIT_VERIFY_OUTSIDE),
            fact("outside-2", Transition.ABSENCE, 122, EXIT_VERIFY_OUTSIDE)), 126)
        assertEquals(emptySet<String>(), confirmed.first.rejectedExitIds)
        assertEquals(exit.event.at, confirmed.second.sessions.single().end)
        assertTrue(confirmed.second.reviews.none { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })

        val sustained = (1L..4L).map { fact("inside-$it", Transition.PRESENCE,
            120 + it, EXIT_VERIFY_INSIDE) }
        val rejected = state(listOf(enter, imprecise) + sustained, 126)
        assertEquals(setOf("exit"), rejected.first.rejectedExitIds)
        assertEquals(1, rejected.second.sessions.size)
        assertTrue(rejected.second.sessions.single().isOpen)
    }
    private fun state(facts: List<RecordedEvent>, minute: Long) = AppSnapshot(
        listOf(office), facts, emptyList(), emptyList(), Policy())
            .let { it.input(zero.plusSeconds(minute * 60)) to it.derive(zero.plusSeconds(minute * 60)) }

    @Test fun fiveInsideSamplesRejectPhantomExitWithoutRestartingGrace() {
        val inside = (1L..5L).map { fact("inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE) }
        val facts = listOf(enter, exit) + inside
        // Three samples reach only three minutes past the EXIT: still pending.
        val pending = state(facts, 123)
        assertEquals(setOf("exit"), pending.first.candidateExitIds)
        assertEquals(115.0, pending.second.intervals.single().minutes, 0.001)
        assertTrue(pending.second.sessions.single().isOpen)
        // A fourth sample at four minutes completes continuous evidence.
        assertEquals(setOf("exit"), state(facts, 124).first.rejectedExitIds)
        val settled = state(facts, 126)
        assertEquals(setOf("exit"), settled.first.rejectedExitIds)
        assertEquals(emptySet<String>(), settled.first.candidateExitIds)
        assertEquals(1, settled.second.sessions.size)
        assertTrue(settled.second.sessions.single().isOpen)
        assertTrue(settled.second.reviews.none { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
        assertEquals(121.0, settled.second.intervals.single().minutes, 0.001)
    }

    @Test fun earlyInsideFixDoesNotDiscardGenuineDeparture() {
        val facts = listOf(enter, exit,
            fact("early-inside", Transition.PRESENCE, 121, EXIT_VERIFY_INSIDE),
            fact("outside-1", Transition.ABSENCE, 122, EXIT_VERIFY_OUTSIDE),
            fact("outside-2", Transition.ABSENCE, 123, EXIT_VERIFY_OUTSIDE),
            fact("return", Transition.ENTER, 160))
        val result = state(facts, 180)
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertTrue(result.first.rejectedExitIds.isEmpty())
        assertEquals(2, result.second.sessions.size)
        assertEquals(exit.event.at, result.second.sessions.first().end)
        assertEquals(facts.last().event.at, result.second.sessions.last().start)
        assertEquals(130.0, result.second.intervals.sumOf { it.minutes }, 0.001)
    }

    @Test fun missingOrOneOutsideSampleLeavesOneOpenUnresolvedCandidate() {
        val facts = listOf(enter, exit,
            fact("outside-once", Transition.ABSENCE, 121, EXIT_VERIFY_OUTSIDE))
        val result = state(facts, 124)
        assertEquals(setOf("exit"), result.first.candidateExitIds)
        assertEquals(setOf("outside-once"), result.first.provisionalAbsenceIds)
        assertEquals(1, result.second.sessions.size)
        assertTrue(result.second.sessions.single().isOpen)
        assertEquals(115.0, result.second.intervals.single().minutes, 0.001)
        assertEquals(1, result.second.reviews.count { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
        // Once the five-minute window has passed the candidate is no longer awaiting a
        // check: it becomes an unresolved departure, credit still ends at the EXIT.
        val expired = state(facts, 130)
        assertTrue(expired.first.candidateExitIds.isEmpty())
        assertEquals(setOf("exit"), expired.first.unconfirmedExitIds)
        assertFalse(expired.second.sessions.single().isOpen)
        assertEquals(exit.event.at, expired.second.sessions.single().end)
        assertEquals(115.0, expired.second.intervals.single().minutes, 0.001)
        assertEquals(1, expired.second.reviews.count { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
    }

    @Test fun historicalPendingExitDoesNotErasePreExitCreditAsStale() {
        val result = state(listOf(enter, exit), 3_000)
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertEquals(setOf("exit"), result.first.unconfirmedExitIds)
        assertFalse(ReviewReason.STALE_OPEN_SESSION in result.second.sessions.single().reviewReasons)
        assertEquals(115.0, result.second.intervals.single().minutes, 0.001)
    }

    @Test fun laterReconciliationOutsideSettlesCandidateAtOriginalExitBoundary() {
        val facts = listOf(enter, exit,
            fact("outside-later", Transition.ABSENCE, 130, "BACKGROUND_LOCATION_RECONCILIATION"))
        val result = state(facts, 131)
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertEquals(exit.event.at, result.second.sessions.single().end)
        assertTrue(result.second.reviews.none { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
    }

    @Test fun quickExitEnterFlapKeepsOneVisit() {
        val quickReturn = RecordedEvent(RawEvent("quick-return", "a", Transition.ENTER,
            exit.event.at.plusSeconds(20)), exit.event.at.plusSeconds(20))
        val result = AppSnapshot(listOf(office), listOf(enter, exit, quickReturn),
            emptyList(), emptyList(), Policy()).derive(exit.event.at.plusSeconds(60))
        assertEquals(1, result.sessions.size)
        assertTrue(result.sessions.single().isOpen)
        assertEquals(116.0, result.intervals.single().minutes, 0.001)
    }

    @Test fun lateReturnCannotEraseUnconfirmedDeparture() {
        val lateReturn = fact("return", Transition.ENTER, 130)
        val noSamples = state(listOf(enter, exit, lateReturn), 140)
        assertTrue(noSamples.first.candidateExitIds.isEmpty())
        assertEquals(setOf("exit"), noSamples.first.unconfirmedExitIds)
        assertEquals(2, noSamples.second.sessions.size)
        assertEquals(1, noSamples.second.reviews.count { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })

        val oneSample = state(listOf(enter, exit,
            fact("outside-once", Transition.ABSENCE, 121, EXIT_VERIFY_OUTSIDE), lateReturn), 140)
        assertEquals(setOf("exit"), oneSample.first.unconfirmedExitIds)
        assertEquals(2, oneSample.second.sessions.size)
        assertEquals(1, oneSample.second.reviews.count { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })

        val lateInside = state(listOf(enter, exit,
            fact("recheck", Transition.PRESENCE, 130, "BACKGROUND_LOCATION_RECONCILIATION")), 140)
        assertEquals(setOf("exit"), lateInside.first.unconfirmedExitIds)
        assertEquals(2, lateInside.second.sessions.size)
        assertEquals(1, lateInside.second.reviews.count { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
    }

    @Test fun bunchedInsideSamplesCannotRejectCandidate() {
        val bunched = (1..5).map { index -> RecordedEvent(
            RawEvent("inside-$index", "a", Transition.PRESENCE,
                exit.event.at.plusSeconds(270 + index.toLong())),
            exit.event.at.plusSeconds(270 + index.toLong()), source = EXIT_VERIFY_INSIDE,
            accuracyMeters = 12f) }
        val pending = state(listOf(enter, exit) + bunched, 124)
        assertTrue(pending.first.rejectedExitIds.isEmpty())
        val result = state(listOf(enter, exit) + bunched, 126)
        assertTrue(result.first.rejectedExitIds.isEmpty())
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertEquals(setOf("exit"), result.first.unconfirmedExitIds)
        // After the window the departure is unresolved: credit ends at the EXIT and the
        // bunched samples remain evidence only, without starting a visit of their own.
        assertEquals(1, result.second.sessions.size)
        assertEquals(exit.event.at, result.second.sessions.single().end)
        assertEquals(115.0, result.second.intervals.sumOf { it.minutes }, 0.001)
        assertTrue(result.second.reviews.any { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
    }

    @Test fun alternatingInsideOutsideSamplesRemainUnresolved() {
        val facts = listOf(enter, exit,
            fact("outside-1", Transition.ABSENCE, 121, EXIT_VERIFY_OUTSIDE),
            RecordedEvent(RawEvent("inside", "a", Transition.PRESENCE,
                exit.event.at.plusSeconds(90)), exit.event.at.plusSeconds(90),
                source = EXIT_VERIFY_INSIDE, accuracyMeters = 12f),
            fact("outside-2", Transition.ABSENCE, 122, EXIT_VERIFY_OUTSIDE))
        val result = state(facts, 124)
        assertEquals(setOf("exit"), result.first.candidateExitIds)
        assertEquals(1, result.second.reviews.count { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
        // After the window the contradictory samples stay unresolved and earn nothing extra.
        val expired = state(facts, 126)
        assertTrue(expired.first.candidateExitIds.isEmpty())
        assertEquals(setOf("exit"), expired.first.unconfirmedExitIds)
        assertTrue(expired.second.reviews.any { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
        assertEquals(115.0, expired.second.intervals.sumOf { it.minutes }, 0.001)
    }

    @Test fun insideAfterConfirmedOutsideStartsFixTimeReturn() {
        val facts = listOf(enter, exit,
            fact("outside-1", Transition.ABSENCE, 121, EXIT_VERIFY_OUTSIDE),
            fact("outside-2", Transition.ABSENCE, 122, EXIT_VERIFY_OUTSIDE),
            fact("inside-return", Transition.PRESENCE, 123, EXIT_VERIFY_INSIDE))
        val result = state(facts, 130)
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertFalse("inside-return" in result.first.provisionalPresenceIds)
        assertEquals(2, result.second.sessions.size)
        assertEquals(exit.event.at, result.second.sessions.first().end)
        assertEquals(facts.last().event.at, result.second.sessions.last().start)
    }

    @Test fun earlyRecoveryPresenceDoesNotFalselyRejectExit() {
        val early = RecordedEvent(RawEvent("early", "a", Transition.PRESENCE,
            exit.event.at.plusSeconds(30)), exit.event.at.plusSeconds(30),
            source = "BACKGROUND_LOCATION_RECONCILIATION", accuracyMeters = 12f)
        val facts = listOf(enter, exit, early,
            fact("outside-1", Transition.ABSENCE, 122, EXIT_VERIFY_OUTSIDE),
            fact("outside-2", Transition.ABSENCE, 123, EXIT_VERIFY_OUTSIDE))
        val result = state(facts, 126)
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertFalse("exit" in result.first.rejectedExitIds)
        // Like an early verification sample, the early routine fix is retained as evidence
        // only: the sustained outside samples confirm the departure at the raw EXIT, and the
        // fix neither restores the closed visit nor opens a phantom new one.
        assertEquals(setOf("early"), result.first.provisionalPresenceIds)
        assertEquals(1, result.second.sessions.size)
        assertEquals(exit.event.at, result.second.sessions.single().end)
        assertEquals(115.0, result.second.intervals.sumOf { it.minutes }, 0.001)
    }

    private fun routine(id: String, secondsAfterExit: Long, source: String = "BACKGROUND_LOCATION_RECONCILIATION") =
        RecordedEvent(RawEvent(id, "a", Transition.PRESENCE, exit.event.at.plusSeconds(secondsAfterExit)),
            exit.event.at.plusSeconds(secondsAfterExit), source = source, accuracyMeters = 17f)

    @Test fun routineInsideFixAtPhantomExitKeepsItAwaitingVerification() {
        // An imprecise platform EXIT and a precise routine inside fix taken moments later. The
        // routine fix must not settle the EXIT as unresolved: that would stop the scheduled
        // verification checks before they could reject it.
        val expected = setOf("FOREGROUND_LOCATION_RECONCILIATION", "BACKGROUND_LOCATION_RECONCILIATION")
        // Pin the set: adding or dropping a source must be a deliberate, reviewed change.
        assertEquals(expected, routineInsideSources)
        for (source in expected) {
            val result = state(listOf(enter, exit, routine("routine", 1, source)), 121)
            assertEquals("source=$source", setOf("exit"), result.first.candidateExitIds)
            assertTrue("source=$source", result.first.unconfirmedExitIds.isEmpty())
            assertEquals("source=$source", setOf("routine"), result.first.provisionalPresenceIds)
            assertEquals("source=$source", 1, result.second.sessions.size)
            assertTrue("source=$source", result.second.sessions.single().isOpen)
            assertEquals("source=$source", exit.event.at, result.second.intervals.single().end)
        }
    }

    @Test fun routineInsideFixCountsTowardRejectingPhantomExit() {
        // The first verification check was imprecise and recorded nothing. The routine fix
        // fills that slot, so the remaining checks still show continuous presence.
        val checks = (2L..4L).map { fact("inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE) }
        val facts = listOf(enter, exit, routine("routine", 30)) + checks
        val result = state(facts, 130)
        assertEquals(setOf("exit"), result.first.rejectedExitIds)
        assertEquals(setOf("routine"), verification(facts, 130).rejectingRoutinePresenceIds)
        assertFalse("routine" in result.first.recoveryPresenceIds)
        assertEquals(1, result.second.sessions.size)
        val visit = result.second.sessions.single()
        assertTrue(visit.isOpen)
        assertTrue(visit.reviewReasons.none { it == ReviewReason.UNCONFIRMED_GAP ||
            it == ReviewReason.UNCONFIRMED_BOUNDARY })
        // One grace window only; credit runs continuously through the phantom EXIT.
        assertEquals(125.0, result.second.intervals.sumOf { it.minutes }, 0.001)
        // Without the routine fix the same checks leave too long an unobserved stretch.
        val withoutRoutine = state(listOf(enter, exit) + checks, 130)
        assertTrue(withoutRoutine.first.rejectedExitIds.isEmpty())
    }

    @Test fun routineInsideFixAloneLeavesExpiredExitUnresolvedWithoutSplitting() {
        val result = state(listOf(enter, exit, routine("routine", 1)), 130)
        assertTrue(result.first.candidateExitIds.isEmpty())
        assertTrue(result.first.rejectedExitIds.isEmpty())
        assertEquals(setOf("exit"), result.first.unconfirmedExitIds)
        assertEquals(1, result.second.sessions.size)
        assertEquals(exit.event.at, result.second.sessions.single().end)
        assertEquals(115.0, result.second.intervals.sumOf { it.minutes }, 0.001)
        // A later routine check, outside the window, establishes current presence.
        val later = state(listOf(enter, exit, routine("routine", 1),
            fact("check", Transition.PRESENCE, 140, "BACKGROUND_LOCATION_RECONCILIATION")), 150)
        assertEquals(2, later.second.sessions.size)
        assertEquals(zero.plusSeconds(140 * 60), later.second.sessions.last().start)
    }

    @Test fun routineInsideFixCannotRejectGenuineDepartureOrOtherOfficeExit() {
        // Outside verification samples after the routine fix still confirm the departure.
        val departedFacts = listOf(enter, exit, routine("routine", 10),
            fact("outside-1", Transition.ABSENCE, 121, EXIT_VERIFY_OUTSIDE),
            fact("outside-2", Transition.ABSENCE, 122, EXIT_VERIFY_OUTSIDE),
            fact("outside-3", Transition.ABSENCE, 123, EXIT_VERIFY_OUTSIDE))
        val departed = state(departedFacts, 130)
        assertTrue(departed.first.rejectedExitIds.isEmpty())
        assertTrue(verification(departedFacts, 130).rejectingRoutinePresenceIds.isEmpty())
        assertEquals(exit.event.at, departed.second.sessions.single().end)
        // The unsafe outage-recovery source keeps ending the window for review.
        val recovery = state(listOf(enter, exit, routine("recovery", 1, "ADAPTIVE_RECOVERY_CONFIRMATION")), 121)
        assertTrue(recovery.first.candidateExitIds.isEmpty())
    }

    private fun verification(facts: List<RecordedEvent>, minute: Long) =
        exitVerificationState(facts, zero.plusSeconds(minute * 60))

    @Test fun laterExitAfterRejectedPhantomNeedsItsOwnEvidence() {
        val firstInside = (1L..5L).map {
            fact("first-inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE)
        }
        val laterExit = fact("later-exit", Transition.EXIT, 150)
        val result = state(listOf(enter, exit) + firstInside + laterExit, 151)
        assertEquals(setOf("exit"), result.first.rejectedExitIds)
        assertEquals(setOf("later-exit"), result.first.candidateExitIds)
        assertEquals(1, result.second.sessions.size)
        assertTrue(result.second.sessions.single().isOpen)
        assertEquals(laterExit.event.at, result.second.intervals.single().end)
    }

    @Test fun delayedExitDeliveryCannotBridgeUnobservedHour() {
        val delayedExit = exit.copy(receivedAt = exit.event.at.plusSeconds(3600))
        val laterInside = (1L..5L).map {
            fact("later-inside-$it", Transition.PRESENCE, 180 + it, EXIT_VERIFY_INSIDE)
        }
        val pending = state(listOf(enter, delayedExit) + laterInside, 183)
        assertEquals(setOf("exit"), pending.first.candidateExitIds)
        assertEquals(setOf("exit"), pending.first.delayedExitIds)
        assertTrue(pending.first.rejectedExitIds.isEmpty())
        assertEquals(exit.event.at, pending.second.intervals.single().end)
        // An hour-late delivery cannot be rejected, but its observed ENTER-to-EXIT span keeps
        // its credit. The unobserved hour earns nothing, and once the window has passed the
        // departure is unresolved; a later routine check or ENTER establishes current presence.
        val resumed = state(listOf(enter, delayedExit) + laterInside, 190)
        assertEquals(115.0, resumed.second.intervals.sumOf { it.minutes }, 0.001)
        assertEquals(exit.event.at, resumed.second.intervals.single().end)
        assertTrue(resumed.second.reviews.any { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
        val checked = state(listOf(enter, delayedExit) + laterInside +
            fact("check", Transition.PRESENCE, 200, "BACKGROUND_LOCATION_RECONCILIATION"), 210)
        assertEquals(fact("check", Transition.PRESENCE, 200).event.at, checked.second.sessions.last().start)
        val quick = RecordedEvent(RawEvent("quick", "a", Transition.ENTER,
            exit.event.at.plusSeconds(20)), delayedExit.receivedAt.plusSeconds(20))
        val uncertain = state(listOf(enter, delayedExit, quick), 186)
        assertEquals(setOf("exit"), uncertain.first.unconfirmedExitIds)
        assertEquals(2, uncertain.second.sessions.size)
    }

    @Test fun moderatelyDelayedExitCanStillBeRejectedByTimelySamples() {
        // Android documents two to three minute alert latency under background limits. The
        // unobserved span that matters is from the EXIT's own observation to the first inside
        // sample; within three minutes, five samples over four minutes reject a phantom EXIT.
        val delivered = exit.copy(receivedAt = exit.event.at.plusSeconds(150))
        val samples = (0L..4L).map { fact("inside-$it", Transition.PRESENCE, 123 + it, EXIT_VERIFY_INSIDE) }
        val result = state(listOf(enter, delivered) + samples, 128)
        assertEquals(setOf("exit"), result.first.rejectedExitIds)
        assertEquals(1, result.second.sessions.size)
        assertTrue(result.second.sessions.single().isOpen)
        assertEquals(123.0, result.second.intervals.single().minutes, 0.001)
        // A first sample later than three minutes after the EXIT leaves too long a gap.
        val late = (0L..4L).map { fact("late-$it", Transition.PRESENCE, 124 + it, EXIT_VERIFY_INSIDE) }
        val unresolved = state(listOf(enter, delivered) + late, 129)
        assertTrue(unresolved.first.rejectedExitIds.isEmpty())
    }

    @Test fun lateVerificationSampleNeverErasesObservedVisitCredit() {
        // Whatever source labels a later inside fix, an EXIT that was actually observed bounds
        // the earlier visit; only a genuine outage recovery split may withhold that credit.
        for (source in listOf(EXIT_VERIFY_INSIDE, "BACKGROUND_LOCATION_RECONCILIATION",
                "ADAPTIVE_LOCATION_CONFIRMATION")) {
            val delayed = exit.copy(receivedAt = exit.event.at.plusSeconds(200))
            val result = state(listOf(enter, delayed, fact("fix", Transition.PRESENCE, 125, source)), 140)
            val first = result.second.intervals.first()
            assertEquals("source=$source", enter.event.at.plusSeconds(300), first.start)
            assertTrue("source=$source", first.end >= exit.event.at)
        }
    }

    @Test fun rejectedExitThenOutsideCheckKeepsCreditThroughLastInsideEvidence() {
        val inside = (1L..5L).map { fact("inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE) }
        val outside = fact("outside", Transition.ABSENCE, 180, "BACKGROUND_LOCATION_RECONCILIATION")
        // No further inside evidence: credit stops at the last verification sample.
        val bare = state(listOf(enter, exit) + inside + outside, 185)
        assertEquals(setOf("exit"), bare.first.rejectedExitIds)
        val visit = bare.second.sessions.single()
        assertEquals(outside.event.at, visit.end)
        assertTrue(ReviewReason.UNCONFIRMED_GAP in visit.reviewReasons)
        assertEquals(inside.last().event.at, bare.second.intervals.single().end)
        assertEquals(120.0, bare.second.intervals.sumOf { it.minutes }, 0.001)
        // A routine inside check recorded during the visit extends defensible credit to it.
        val corroborated = state(listOf(enter, exit) + inside +
            fact("check", Transition.PRESENCE, 150, PRESENCE_CORROBORATION) + outside, 185)
        assertEquals(1, corroborated.second.sessions.size)
        assertEquals(145.0, corroborated.second.intervals.sumOf { it.minutes }, 0.001)
        assertTrue(ReviewReason.UNCONFIRMED_GAP in corroborated.second.sessions.single().reviewReasons)
    }

    @Test fun outsideCheckWithoutInsideEvidenceStillEarnsNothing() {
        // An ordinary missed EXIT keeps the documented behaviour: an ENTER alone does not
        // establish when the visit ended, so the whole span stays uncredited and reviewable.
        val result = state(listOf(enter,
            fact("outside", Transition.ABSENCE, 300, "BACKGROUND_LOCATION_RECONCILIATION")), 301)
        assertTrue(result.second.intervals.isEmpty())
        assertTrue(ReviewReason.UNCONFIRMED_GAP in result.second.sessions.single().reviewReasons)
    }

    @Test fun corroborationIsRequestedForAnOpenAutomaticVisit() {
        val inside = (1L..5L).map { fact("inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE) }
        val rejected = AppSnapshot(listOf(office), listOf(enter, exit) + inside, emptyList(), emptyList(), Policy())
        assertTrue(needsPresenceCorroboration(rejected, zero.plusSeconds(140 * 60), "a"))
        val ordinary = AppSnapshot(listOf(office), listOf(enter), emptyList(), emptyList(), Policy())
        assertTrue(needsPresenceCorroboration(ordinary, zero.plusSeconds(140 * 60), "a"))
        assertFalse(needsPresenceCorroboration(rejected, zero.plusSeconds(140 * 60), "b"))
        val closed = AppSnapshot(listOf(office), listOf(enter, exit), emptyList(), emptyList(), Policy())
        assertFalse(needsPresenceCorroboration(closed, zero.plusSeconds(140 * 60), "a"))
    }

    @Test fun newlyRejectedExitRequestsPlatformResync() {
        val inside = (1L..5L).map { fact("inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE) }
        val before = exitVerificationState(listOf(enter, exit) + inside.take(3), zero.plusSeconds(124 * 60))
        val after = exitVerificationState(listOf(enter, exit) + inside.take(4), zero.plusSeconds(124 * 60))
        assertEquals(setOf("exit"), newlyRejectedExitIds(before, after))
        assertTrue(newlyRejectedExitIds(after, after).isEmpty())
    }

    @Test fun otherOfficeArrivalCapsPreviouslyRejectedExitVisit() {
        val inside = (1L..5L).map {
            fact("inside-$it", Transition.PRESENCE, 120 + it, EXIT_VERIFY_INSIDE)
        }
        val b = office.copy(id = "b", name = "Synthetic second office", latitude = 1.0)
        val bArrival = RecordedEvent(RawEvent("b-enter", "b", Transition.ENTER,
            zero.plusSeconds(150 * 60)), zero.plusSeconds(150 * 60))
        val snapshot = AppSnapshot(listOf(office, b), listOf(enter, exit) + inside + bArrival,
            emptyList(), emptyList(), Policy())
        val input = snapshot.input(zero.plusSeconds(180 * 60))
        val result = snapshot.derive(input.now)
        assertEquals(setOf("exit"), input.rejectedExitIds)
        val a = result.sessions.single { it.officeId == "a" }
        assertTrue(a.isOpen)
        assertTrue(ReviewReason.UNCONFIRMED_BOUNDARY in a.reviewReasons)
        // Credit for A stops at its own last inside sample, not at B's arrival: the travel
        // between them is unobserved. A: 5–125 (120 min); B: 155–180 (25 min).
        assertEquals(inside.last().event.at, result.intervals.first().end)
        assertEquals(145.0, result.intervals.sumOf { it.minutes }, 0.001)
        // Viewing the same history the next day must not mark A stale and erase that credit.
        val nextDay = snapshot.derive(zero.plusSeconds(20 * 3600))
        assertTrue(nextDay.sessions.single { it.officeId == "a" }.reviewReasons.none { it == ReviewReason.STALE_OPEN_SESSION })
        assertEquals(inside.last().event.at, nextDay.intervals.first().end)
        for (returnType in listOf(Transition.ENTER, Transition.PRESENCE)) {
            val returning = RecordedEvent(RawEvent("a-return", "a", returnType,
                zero.plusSeconds(180 * 60)), zero.plusSeconds(180 * 60),
                source = if (returnType == Transition.ENTER) "PLAY_SERVICES_GEOFENCE"
                    else EXIT_VERIFY_INSIDE)
            val resumed = snapshot.copy(eventEvidence = snapshot.eventEvidence + returning)
                .derive(zero.plusSeconds(210 * 60))
            val aVisits = resumed.sessions.filter { it.officeId == "a" }
            assertEquals(2, aVisits.size)
            assertEquals(returning.event.at, aVisits.last().start)
            assertTrue(aVisits.last().isOpen)
            assertTrue(resumed.intervals.any { aVisits.last().id in it.sessionIds &&
                it.end == zero.plusSeconds(210 * 60) })
        }
    }

    @Test fun laterExitCannotBeRejectedWithAnEarlierEpochsSamples() {
        val x1 = fact("x1", Transition.EXIT, 120).let { it.copy(receivedAt = it.event.at.plusSeconds(10)) }
        val x2 = fact("x2", Transition.EXIT, 180).let { it.copy(receivedAt = it.event.at.plusSeconds(10)) }
        val early = listOf(121L, 122L, 123L).map { fact("i$it", Transition.PRESENCE, it, EXIT_VERIFY_INSIDE) }
        val late = listOf(RecordedEvent(RawEvent("i4", "a", Transition.PRESENCE, x2.event.at.plusSeconds(30)),
                x2.event.at.plusSeconds(30), source = EXIT_VERIFY_INSIDE, accuracyMeters = 12f),
            RecordedEvent(RawEvent("i5", "a", Transition.PRESENCE, x2.event.at.plusSeconds(90)),
                x2.event.at.plusSeconds(90), source = EXIT_VERIFY_INSIDE, accuracyMeters = 12f))
        val result = state(listOf(enter, x1) + early + x2 + late, 240)
        assertTrue(result.first.rejectedExitIds.isEmpty())
        assertTrue(result.second.intervals.none { it.end > x1.event.at })
    }

    @Test fun earlyInsideSampleAfterExpiryDoesNotRestoreOrStartCredit() {
        // A genuine departure whose only decisive check, 40 seconds later, still read inside.
        val sample = RecordedEvent(RawEvent("early", "a", Transition.PRESENCE, exit.event.at.plusSeconds(40)),
            exit.event.at.plusSeconds(40), source = EXIT_VERIFY_INSIDE, accuracyMeters = 12f)
        for (minute in listOf(126L, 180L, 480L)) {
            val result = state(listOf(enter, exit, sample), minute)
            assertEquals("minute=$minute", 115.0, result.second.intervals.sumOf { it.minutes }, 0.001)
            assertFalse(result.second.sessions.any { it.isOpen })
            assertTrue(result.second.reviews.any { it.reason == ReviewReason.UNCONFIRMED_BOUNDARY })
        }
    }
}
