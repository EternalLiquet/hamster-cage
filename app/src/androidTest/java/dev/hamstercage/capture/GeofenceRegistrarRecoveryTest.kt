package dev.hamstercage.capture

import android.Manifest
import android.app.PendingIntent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.location.GeofencingRequest
import dev.hamstercage.offices.OfficeRegistrationIntent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Checks the platform operation sequence without relying on location delivery. */
@RunWith(AndroidJUnit4::class)
class GeofenceRegistrarRecoveryTest {
    @Test fun disabledDeletedAndEditedOfficesReplaceOnlyTheDesiredSet() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)

        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a, b), true).registration)
        assertTrue(registrar.appliedSetMatches(listOf(b, a), 0L))
        assertFalse(registrar.appliedSetMatches(listOf(b), 0L)) // saved edit, collector still pending
        assertFalse(registrar.appliedSetMatches(listOf(a, b), 1L))
        assertEquals(setOf("a", "b"), operations.registered)
        assertEquals(2, operations.adds)

        // A disabled office drops out of registrationIntents. Removing a saved
        // office has the same desired-set effect; neither case touches raw facts.
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(b), true).registration)
        assertTrue(registrar.appliedSetMatches(listOf(b), 0L))
        assertFalse(registrar.appliedSetMatches(listOf(a, b), 0L))
        assertEquals(setOf("b"), operations.registered)
        assertEquals(3, operations.adds)

        val edited = b.copy(radiusMeters = 300f)
        assertFalse(registrar.appliedSetMatches(listOf(edited), 0L))
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(edited), true).registration)
        assertTrue(registrar.appliedSetMatches(listOf(edited), 0L))
        assertEquals(setOf("b"), operations.registered)
        assertEquals(300f, operations.radiusByOffice.getValue("b"), 0f)

        assertEquals(RegistrationStatus.NO_OFFICES, registrar.synchronize(emptyList(), true).registration)
        assertFalse(registrar.appliedSetMatches(emptyList(), 0L))
        assertTrue(operations.registered.isEmpty())

        // A new process has no in-memory lastApplied and must reapply the set.
        val restarted = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.ACTIVE, restarted.synchronize(listOf(a), true).registration)
        assertEquals(setOf("a"), operations.registered)
        repeat(2) {
            assertEquals(RegistrationStatus.ACTIVE, restarted.synchronize(listOf(a), true, force = true).registration)
            assertEquals(setOf("a"), operations.registered)
        }
    }

    @Test fun failedCleanupNeverReportsActiveAndRetryRemovesStaleOffice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a, b), true).registration)

        operations.failRemoval = true
        assertEquals(RegistrationStatus.FAILED, registrar.synchronize(listOf(b), true).registration)
        assertEquals(setOf("a", "b"), operations.registered)

        operations.failRemoval = false
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(b), true).registration)
        assertEquals(setOf("b"), operations.registered)
    }

    @Test fun partialAddFailureRetainsSuccessAndRetryRegistersCompleteSet() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences().apply { failAddNumber = 2 }
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val desired = listOf(office("a", 150f), office("b", 150f))

        assertEquals(RegistrationStatus.FAILED, registrar.synchronize(desired, true).registration)
        // The successful first add is retained. Retry replays both IDs without a tear-down.
        assertEquals(setOf("a"), operations.registered)

        operations.failAddNumber = null
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(desired, true).registration)
        assertEquals(setOf("a", "b"), operations.registered)
    }

    @Test fun interruptedSecondAddKeepsExistingFencesAndRestartRetiresObsoleteId() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)
        val c = office("c", 150f)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a, b), true).registration)
        operations.hangAddNumber = operations.adds + 2
        assertEquals(null, withTimeoutOrNull(500) { registrar.synchronize(listOf(b, c), true, force = true) })
        assertFalse(registrar.appliedSetMatches(listOf(a, b), 0L))
        assertEquals(setOf("b"), operations.registered)
        assertEquals(setOf("b", "c"), inventory.state?.ids)

        operations.hangAddNumber = null
        val restarted = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.ACTIVE, restarted.synchronize(listOf(b, c), true).registration)
        assertEquals(setOf("b", "c"), operations.registered)
        assertEquals(setOf("b", "c"), inventory.state?.ids)
    }

    @Test fun failedNewAddPreservesUnchangedOfficeUntilRetry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a), true).registration)
        operations.failAddNumber = operations.adds + 2
        assertEquals(RegistrationStatus.FAILED, registrar.synchronize(listOf(a, b), true).registration)
        assertFalse(registrar.appliedSetMatches(listOf(a), 0L))
        assertEquals(setOf("a"), operations.registered)
        operations.failAddNumber = null
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a, b), true).registration)
        assertEquals(setOf("a", "b"), operations.registered)
    }

    @Test fun disabledOfficeIsRetiredEvenWhenLaterAddFails() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a), true).registration)
        operations.failAddNumber = operations.adds + 1
        assertEquals(RegistrationStatus.FAILED, registrar.synchronize(listOf(b), true).registration)
        assertTrue(operations.registered.isEmpty())
        assertEquals(setOf("b"), inventory.state?.ids)
        operations.failAddNumber = null
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(b), true).registration)
        assertEquals(setOf("b"), operations.registered)
    }

    @Test fun metadataOnlyEditBeforeRestartKeepsWorkingFenceWhenAddFails() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val desired = listOf(office("a", 150f))
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(desired, true,
            versions = mapOf("a" to 1L)).registration)
        val fingerprint = geometryFingerprint(desired.single())
        assertEquals(fingerprint, inventory.state?.geometry?.get("a"))
        operations.failAddNumber = operations.adds + 1
        // Room's name/grace version advanced before this new process observed an update.
        val restarted = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.FAILED, restarted.synchronize(desired, true,
            versions = mapOf("a" to 3L)).registration)
        assertEquals(setOf("a"), operations.registered)
        assertTrue(operations.removedIds.isEmpty())
        assertEquals(fingerprint, inventory.state?.geometry?.get("a"))
    }

    @Test fun changedBoundaryIsRetiredBeforeFailedAddAndRestartRecovers() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a, b), true,
            versions = mapOf("a" to 1, "b" to 1)).registration)
        operations.failAddNumber = operations.adds + 1
        val edited = a.copy(radiusMeters = 300f)
        assertEquals(RegistrationStatus.FAILED, registrar.synchronize(listOf(edited, b), true,
            versions = mapOf("a" to 1, "b" to 1)).registration)
        assertEquals(setOf("b"), operations.registered)
        assertFalse(registrar.appliedSetMatches(listOf(a, b), 0L))
        operations.failAddNumber = null
        val restarted = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.ACTIVE, restarted.synchronize(listOf(edited, b), true,
            versions = mapOf("a" to 1, "b" to 1)).registration)
        assertEquals(setOf("a", "b"), operations.registered)
        assertEquals(300f, operations.radiusByOffice.getValue("a"), 0f)
    }

    @Test fun changedGeometryWithSameVersionIsRemovedBeforeRestartAdd() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val a = office("a", 150f)
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a), true,
            versions = mapOf("a" to 8L)).registration)
        operations.failAddNumber = operations.adds + 1
        val edited = a.copy(latitude = 1.0)
        val restarted = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.FAILED, restarted.synchronize(listOf(edited), true,
            versions = mapOf("a" to 8L)).registration)
        assertEquals(listOf("a"), operations.removedIds)
        assertTrue(operations.registered.isEmpty())
        operations.failAddNumber = null
        assertEquals(RegistrationStatus.ACTIVE, restarted.synchronize(listOf(edited), true,
            versions = mapOf("a" to 8L)).registration)
        assertEquals(setOf("a"), operations.registered)
    }

    @Test fun missingVersionsAfterRestartRetiresUnprovenGeometry() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val a = office("a", 150f)
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a), true).registration)
        operations.failAddNumber = operations.adds + 1
        val restarted = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        assertEquals(RegistrationStatus.FAILED, restarted.synchronize(listOf(a.copy(radiusMeters = 300f)), true).registration)
        assertTrue(operations.registered.isEmpty())
    }

    @Test fun rejectedExitResyncReaddsOnlyThatOfficeWithInitialEnter() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val operations = RecordingFences()
        val inventory = MemoryInventory()
        val registrar = GeofenceRegistrar(context, operations = operations, inventory = inventory)
        val a = office("a", 150f)
        val b = office("b", 150f)
        assertEquals(RegistrationStatus.ACTIVE, registrar.synchronize(listOf(a, b), true).registration)
        assertEquals(listOf(0, 0), operations.initialTriggers)

        assertTrue(registrar.resyncInside(listOf(a), 0L))
        // Same request ID and PendingIntent replace the fence; only the initial trigger differs.
        assertEquals(listOf(0, 0, GeofencingRequest.INITIAL_TRIGGER_ENTER), operations.initialTriggers)
        assertEquals(listOf("a"), operations.lastAddIds)
        assertEquals(setOf("a", "b"), operations.registered)

        // An office outside the applied set, a stale edit or another generation is never re-added.
        assertFalse(registrar.resyncInside(listOf(office("c", 150f)), 0L))
        assertFalse(registrar.resyncInside(listOf(a.copy(radiusMeters = 300f)), 0L))
        assertFalse(registrar.resyncInside(listOf(a), 1L))
        assertEquals(3, operations.adds)
    }

    @Test fun registrationTokenIsVisibleOnlyAfterItWasCreated() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        grantLocation()
        val unusedGeneration = 9_000L + (System.nanoTime() % 1_000L)
        // Earlier generations are treated as retired so no real reset journal is touched.
        val retired = object : FenceRetirementLedger {
            override suspend fun retiredThrough() = unusedGeneration - 1
            override suspend fun markRetiredThrough(generation: Long) = Unit
        }
        val registrar = GeofenceRegistrar(context, operations = RecordingFences(), retirement = retired, inventory = MemoryInventory())
        assertEquals(false, registrar.registrationTokenPresent(unusedGeneration))
        assertEquals(RegistrationStatus.ACTIVE,
            registrar.synchronize(listOf(office("a", 150f)), true, generation = unusedGeneration).registration)
        // A second registrar instance (as a new process would create) still sees the system token.
        // Survival across a real reclaim, force-stop or reboot needs a device and is not shown here.
        assertEquals(true, GeofenceRegistrar(context, operations = RecordingFences(), retirement = retired, inventory = MemoryInventory())
            .registrationTokenPresent(unusedGeneration))
        registrar.pendingIntent(unusedGeneration).cancel()
        assertEquals(false, registrar.registrationTokenPresent(unusedGeneration))
    }

    private fun grantLocation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val packageName = instrumentation.targetContext.packageName
        listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION).forEach {
            instrumentation.uiAutomation.grantRuntimePermission(packageName, it)
        }
    }

    private fun office(id: String, radius: Float) = OfficeRegistrationIntent(id, 0.0, 0.0, radius)

    private class MemoryInventory : FenceInventory {
        var state: FenceInventoryState? = null
        override suspend fun read() = state
        override suspend fun save(generation: Long, ids: Set<String>, geometry: Map<String, String>) {
            state = FenceInventoryState(generation, ids, geometry)
        }
    }

    private class RecordingFences : FenceOperations {
        var failRemoval = false
        var failAddNumber: Int? = null
        var hangAddNumber: Int? = null
        var adds = 0
        val initialTriggers = mutableListOf<Int>()
        var lastAddIds = emptyList<String>()
        val removedIds = mutableListOf<String>()
        val registered = mutableSetOf<String>()
        val radiusByOffice = mutableMapOf<String, Float>()

        override suspend fun remove(intent: PendingIntent) {
            if (failRemoval) error("synthetic cleanup failure")
            registered.clear()
            radiusByOffice.clear()
        }

        override suspend fun removeIds(ids: List<String>) {
            removedIds += ids
            if (failRemoval) error("synthetic cleanup failure")
            registered.removeAll(ids.toSet())
            ids.forEach(radiusByOffice::remove)
        }

        override suspend fun add(request: GeofencingRequest, intent: PendingIntent) {
            adds++
            if (adds == hangAddNumber) awaitCancellation()
            if (adds == failAddNumber) error("synthetic partial-add failure")
            initialTriggers += request.initialTrigger
            lastAddIds = request.geofences.map { it.requestId }
            request.geofences.forEach { fence ->
                registered += fence.requestId
                radiusByOffice[fence.requestId] = fence.radius
            }
        }
    }
}
