package dev.hamstercage.ui

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.hamstercage.capture.CaptureStatus
import dev.hamstercage.capture.RegistrationStatus
import dev.hamstercage.capture.CaptureController
import dev.hamstercage.capture.MonitoringStore
import dev.hamstercage.capture.WeekdayReconciliation
import dev.hamstercage.location.LocationSetup
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class WeekdayMonitoringUiTest {
    // MainActivity.onResume reconciles the emulator's actual permissions and can
    // cancel the synthetic job before the opt-out button is ever pressed.
    @get:Rule val compose = createAndroidComposeRule<OfficeTestActivity>()

    @Test fun disclosureLastVerifiedAndDisableControlAreVisible() {
        var toggle: Boolean? = null
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                LocationSetupPanel(LocationSetup(true, true, true, true, true), "Allow all the time",
                    {}, {}, {}, {}, RegistrationStatus.ACTIVE, captureStatus = CaptureStatus(
                        RegistrationStatus.ACTIVE, monitoringEnabled = true,
                        lastVerifiedAt = Instant.parse("2026-09-28T19:30:00Z"),
                        lastCheckResult = "Inside office"), policyZone = ZoneId.of("America/New_York"),
                    setMonitoringEnabled = { toggle = it })
                }
            }
        }
        compose.onNodeWithText("Attendance monitoring enabled").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Last verified Mon 3:30 PM · weekday checks 7 AM–7 PM")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Latest check: Inside an office area").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("the app may run up to five quick checks over five minutes", substring = true)
            .performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Disable attendance monitoring") and hasClickAction()).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(false, toggle) }
    }

    @Test fun disabledStateIsDistinctFromRegistrationFailure() {
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                LocationSetupPanel(LocationSetup(true, true, true, true, true), "Allow all the time",
                    {}, {}, {}, {}, RegistrationStatus.DISABLED, captureStatus = CaptureStatus(
                        RegistrationStatus.DISABLED, monitoringEnabled = false))
                }
            }
        }
        compose.onNodeWithText("Attendance monitoring turned off").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Attendance monitoring is off.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Enable attendance monitoring").performScrollTo().assertIsDisplayed()
    }

    @Test fun continueWithoutDetectionStopsMonitoringAndWorkBeforeHidingSetup() {
        val context = compose.activity.applicationContext
        // Exercise a real transition on the clean preview fixture. Never override a
        // pre-existing opt-out just to arrange test state.
        assertTrue("Expected a clean monitoring fixture", runBlocking { MonitoringStore.read(context).enabled })
        try {
            verifyMonitoringOptOut(context)
        } finally {
            // The test persists the opt-out. Restore the original switch for a repeat run.
            runBlocking { MonitoringStore.setEnabled(context, true) }
        }
    }

    private fun verifyMonitoringOptOut(context: Context) {
        val work = WorkManager.getInstance(context)
        var enabled by mutableStateOf(true)
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocationSetupPanel(LocationSetup(true, true, true, true, true), "Allow all the time",
                        {}, {}, {}, {}, RegistrationStatus.ACTIVE,
                        captureStatus = CaptureStatus(if (enabled) RegistrationStatus.ACTIVE else RegistrationStatus.DISABLED,
                            monitoringEnabled = enabled),
                        setMonitoringEnabled = {
                            CaptureController.get(context).setMonitoringEnabled(it)
                            enabled = it
                        })
                }
            }
        }
        fun jobs() = work.getWorkInfosForUniqueWork(WeekdayReconciliation.NAME).get(5, TimeUnit.SECONDS)
        fun active(job: WorkInfo) = job.state == WorkInfo.State.ENQUEUED || job.state == WorkInfo.State.RUNNING
        // Keep the real periodic request pending so this test never needs a location fix.
        WeekdayReconciliation.schedule(context, needsFastCheck = false, initialDelayMinutes = 15)
        compose.waitUntil(10_000) { jobs().any(::active) }
        val target = jobs().single(::active).id
        compose.onNodeWithText("Continue without detection").performScrollTo().performClick()
        compose.waitUntil(15_000) {
            compose.onAllNodesWithText("Attendance monitoring disabled").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Office boundaries and weekday checks are off. You can still browse and enter attendance manually.")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Review and re-enable detection").performScrollTo().assertIsDisplayed()
        assertFalse(runBlocking { MonitoringStore.read(context).enabled })
        compose.waitUntil(10_000) { jobs().none(::active) }
        assertEquals(WorkInfo.State.CANCELLED, jobs().single { it.id == target }.state)
        compose.onNodeWithText("Review and re-enable detection").performClick()
        compose.onNodeWithText("Enable attendance monitoring").performScrollTo().assertIsDisplayed()
    }

    @Test fun failedStopDoesNotClaimMonitoringWasDisabled() {
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocationSetupPanel(LocationSetup(true, true, true, true, true), "Allow all the time",
                        {}, {}, {}, {}, RegistrationStatus.ACTIVE,
                        captureStatus = CaptureStatus(RegistrationStatus.ACTIVE, monitoringEnabled = true),
                        setMonitoringEnabled = { throw IllegalStateException("synthetic") })
                }
            }
        }
        compose.onNodeWithText("Continue without detection").performScrollTo().performClick()
        compose.onNodeWithText("Attendance monitoring could not be changed. Retry or review app settings.")
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Attendance monitoring disabled").assertDoesNotExist()
    }
}
