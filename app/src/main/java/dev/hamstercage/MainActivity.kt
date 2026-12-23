package dev.hamstercage

import android.graphics.Color
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import dev.hamstercage.capture.BoundaryCheckLog
import dev.hamstercage.capture.MonitoringStore
import dev.hamstercage.capture.CaptureController
import dev.hamstercage.capture.ForegroundReconciliation
import dev.hamstercage.capture.CaptureHealth
import dev.hamstercage.capture.CaptureWriteGate
import dev.hamstercage.capture.CoverageStore
import dev.hamstercage.data.HamsterRepository
import dev.hamstercage.data.StorageState
import dev.hamstercage.data.SystemTimeSource
import dev.hamstercage.location.BackgroundPermissionAction
import dev.hamstercage.location.LocationPermissions
import dev.hamstercage.location.LocationSetup
import dev.hamstercage.offices.OfficeLocationServices
import dev.hamstercage.location.backgroundPermissionAction
import dev.hamstercage.privacy.PrivacyController
import dev.hamstercage.privacy.PrivacyResetState
import dev.hamstercage.privacy.PrivacyResetStore
import dev.hamstercage.privacy.PrivacyStorageState
import dev.hamstercage.privacy.privacyVisibleStorage
import dev.hamstercage.ui.HamsterApp
import dev.hamstercage.ui.DayShareFiles
import dev.hamstercage.ui.dayShareIntent
import dev.hamstercage.ui.OfficeActions
import dev.hamstercage.ui.CorrectionActions
import dev.hamstercage.ui.CalendarActions
import dev.hamstercage.ui.PrivacyActions
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collect
import java.io.File
import java.time.LocalDate

class MainActivity : ComponentActivity() {
    private var locationSetup by mutableStateOf(LocationSetup())
    private var setupError by mutableStateOf<String?>(null)
    private val daySaveModel by lazy { ViewModelProvider(this)[DaySaveViewModel::class.java] }
    private val saveDocument = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")) { uri ->
        daySaveModel.finishDocumentResult(applicationContext, uri)
    }
    private var fullResetRequested by mutableStateOf(false)
    private val foregroundRequest = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { refreshLocationSetup() }
    private val backgroundRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshLocationSetup() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        daySaveModel.restore(savedInstanceState)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                daySaveModel.pickerRequest.collect { request ->
                    if (request != null) daySaveModel.launchPicker { name -> saveDocument.launch(name) }
                }
            }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        val repository = HamsterRepository.get(this)
        val officeLocations = OfficeLocationServices(this)
        val foregroundReconciliation = ForegroundReconciliation(this, officeLocations)
        val privacy = PrivacyController.get(this)
        DayShareFiles.clearExpired(cacheDir)
        CaptureController.get(this)
        setContent {
            val visible = remember(repository, privacy) {
                privacyVisibleStorage(privacy.state, freshStorage = { repository.state },
                    freshCoverage = { CoverageStore.state(this).map { it } },
                    freshDiagnostics = { repository.registrationDiagnostics },
                    freshBoundaryChecks = { BoundaryCheckLog.state(this) },
                    freshWeekdayChecks = { MonitoringStore.runs(this) })
            }
            val presentation by visible.collectAsState(
                initial = PrivacyStorageState(PrivacyResetState.Unavailable, StorageState.Unavailable))
            val storageState = presentation.storage
            val privacyState = presentation.reset
            val coverage = presentation.coverage
            val captureStatus by CaptureHealth.state.collectAsState()
            // Diagnostics share the reset generation and wait for a fresh post-reset query.
            val registrationDiagnostics = presentation.registrationDiagnostics
            val editingGeneration = (privacyState as? PrivacyResetState.Idle)?.generation
            suspend fun historyWrite(action: suspend () -> Unit) = CaptureWriteGate.mutex.withLock {
                check(editingGeneration != null &&
                    PrivacyResetStore.read(this@MainActivity) == PrivacyResetState.Idle(editingGeneration)) {
                    "Attendance changed; reopen the editor."
                }
                action()
            }
            HamsterApp(timeSource = SystemTimeSource(), storageState = storageState, locationSetup = locationSetup,
                captureStatus = captureStatus, coverage = coverage, privacyState = privacyState,
                fullResetRequested = fullResetRequested,
                correctionActions = CorrectionActions(SystemTimeSource()::now, HamsterRepository::newId,
                    { edit -> historyWrite { repository.commitAttendanceEdit(edit) } }),
                backgroundOptionLabel = LocationPermissions.backgroundOptionLabel(this), setupError = setupError,
                requestForeground = { foregroundRequest.launch(LocationPermissions.foregroundPermissions) },
                requestBackground = { requestBackground() },
                openAppSettings = { openSettings(LocationPermissions.appSettings(this)) },
                openDeviceSettings = { openSettings(LocationPermissions.deviceSettings()) },
                reconcileOffice = { foregroundReconciliation.check {
                    lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                } },
                setMonitoringEnabled = { enabled -> withContext(NonCancellable) {
                    CaptureController.get(this@MainActivity).setMonitoringEnabled(enabled)
                } },
                officeActions = OfficeActions(
                    newId = HamsterRepository::newId,
                    version = repository::officeVersion,
                    save = repository::saveOffice,
                    search = officeLocations::search,
                    current = officeLocations::current,
                    tile = officeLocations::tile,
                    requestForeground = { foregroundRequest.launch(LocationPermissions.foregroundPermissions) },
                    openDeviceSettings = { openSettings(LocationPermissions.deviceSettings()) },
                ), savePolicy = { settings, expected -> repository.savePolicy(settings, expected) },
                calendarActions = CalendarActions(
                    { value -> historyWrite { repository.saveExclusion(value) } },
                    { date -> historyWrite { repository.removeExclusion(date) } },
                    { date, enabled -> historyWrite { repository.setWfh(date, enabled) } }),
                privacyActions = PrivacyActions(privacy::deleteHistory, privacy::recoverPending, {
                    privacy.resetAllAppData().also { if (it) fullResetRequested = true }
                }),
                appVersion = packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown",
                shareError = daySaveModel.shareError, shareNotice = daySaveModel.shareNotice,
                saveDayDiagnostics = { json, date, generation ->
                    daySaveModel.startDaySave(applicationContext, json, date, generation)
                },
                registrationDiagnostics = registrationDiagnostics,
                boundaryChecks = presentation.boundaryChecks,
                weekdayChecks = presentation.weekdayChecks,
                shareDayDiagnostics = { json, date, generation ->
                    lifecycleScope.launch {
                        CaptureWriteGate.mutex.withLock {
                            if (PrivacyResetStore.read(this@MainActivity) != PrivacyResetState.Idle(generation)) {
                                daySaveModel.shareError = "Attendance changed. Reopen the day before sharing."
                            } else shareDayDiagnostics(json, date)
                        }
                    }
                })
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        daySaveModel.save(outState)
    }

    override fun onResume() {
        super.onResume()
        refreshLocationSetup()
    }

    private fun refreshLocationSetup() {
        locationSetup = LocationPermissions.read(this)
        CaptureController.get(this).updatePermissionReady(locationSetup.prerequisitesReady)
        setupError = null
    }

    private fun requestBackground() {
        // Re-read permission state at the action boundary, including a revocation since rendering.
        refreshLocationSetup()
        when (backgroundPermissionAction(Build.VERSION.SDK_INT, locationSetup)) {
            BackgroundPermissionAction.FOREGROUND_FIRST -> setupError = "Allow precise foreground location before setting up background detection."
            BackgroundPermissionAction.REQUEST_BACKGROUND -> backgroundRequest.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            BackgroundPermissionAction.OPEN_SETTINGS -> openSettings(LocationPermissions.appSettings(this))
            BackgroundPermissionAction.NONE -> Unit
        }
    }

    private fun openSettings(intent: android.content.Intent) {
        try { startActivity(intent) }
        catch (_: ActivityNotFoundException) { setupError = "System settings could not be opened. Use your device's Settings app to review location permissions." }
    }

    private fun shareDayDiagnostics(json: String, date: LocalDate) {
        daySaveModel.shareError = null
        daySaveModel.shareNotice = null
        var file: File? = null
        try {
            val created = DayShareFiles.create(cacheDir, date, json)
            file = created
            val uri = FileProvider.getUriForFile(this, "$packageName.daydiagnostics", created)
            val send = dayShareIntent(this, uri)
            startActivity(Intent.createChooser(send, "Share day data"))
            Handler(Looper.getMainLooper()).postDelayed({ created.delete() }, 60 * 60 * 1000L)
        } catch (_: Exception) {
            file?.delete()
            daySaveModel.shareError = "Couldn't share this day, or the file was too large. No data was sent."
        }
    }
}
