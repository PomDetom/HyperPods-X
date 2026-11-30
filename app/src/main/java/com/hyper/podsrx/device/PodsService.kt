package com.hyper.podsrx.device

import android.os.Handler
import android.os.Looper
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.protocol.ControlCommands
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * In-process facade routing App UI actions and preview requests to the Bluetooth host's Hub.
 * The App holds no AACP socket and runs no background foreground service.
 */
object PodsService {
    const val EQ_COMMAND = ControlCommands.EQUALIZER

    private val strings get() = DeviceRepository.app.stringResolver()
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lidHandler = Handler(Looper.getMainLooper())

    @Volatile private var hubClient: HubClient? = null
    @Volatile private var popup: PopupController? = null

    fun attach() {
        ensureAttached()
    }

    fun enableHostManagement() {
        val client = ensureAttached()
        client.setEarAutomation(DeviceRepository.state.value.earAutomation)
        client.setHostMode(true)
    }

    fun disableHostManagement() {
        val client = ensureAttached()
        client.setHostMode(false)
    }

    fun setControl(id: Int, value: Int) {
        val state = DeviceRepository.state.value
        if (!state.hostManaged || state.address.isBlank()) {
            DeviceRepository.message(R.string.connect_earbuds_first)
            return
        }
        val current = state.controls[id].orEmpty()
        ensureAttached().submitControl(id, Controls.valuesForWrite(id, value, current))
    }

    fun pendingControlValue(id: Int): Int? = DeviceRepository.state.value.hub?.pendingValues?.get(id)

    fun setEqualizer(values: List<Int>) {
        val state = DeviceRepository.state.value
        if (!state.hostManaged || state.address.isBlank()) {
            DeviceRepository.message(R.string.connect_earbuds_first)
            return
        }
        ensureAttached().submitControl(EQ_COMMAND, values)
    }

    fun setCallControl(flipped: Boolean) {
        val state = DeviceRepository.state.value
        if (!state.hostManaged || state.address.isBlank()) {
            DeviceRepository.message(R.string.connect_earbuds_first)
            return
        }
        val current = state.controls[ControlCommands.CALL] ?: return
        val values = ControlCommands.callControlValues(flipped, current) ?: return
        ensureAttached().submitControl(ControlCommands.CALL, values)
    }

    fun previewPopup() {
        ensureAttached()
        popup?.show(PopupReason.PREVIEW, preview = true)
    }

    fun previewIsland() {
        ensureAttached()
        popup?.show(PopupReason.ISLAND_PREVIEW, preview = true)
    }

    fun refreshHubDiagnostics() {
        hubClient?.refreshDiagnostics()
    }

    suspend fun setAlias(address: String, name: String): Boolean = ensureAttached().setAlias(address, name)

    fun spatialBeginCalibration() {
        if (!requireHostManaged()) return
        ensureAttached().spatialAction(HubBundles.SPATIAL_ACTION_BEGIN_CALIBRATION)
    }

    fun spatialCancelCalibration() {
        if (!DeviceRepository.state.value.hostManaged) return
        hubClient?.spatialAction(HubBundles.SPATIAL_ACTION_CANCEL_CALIBRATION)
    }

    fun spatialCalibrate() {
        if (!requireHostManaged()) return
        ensureAttached().spatialAction(HubBundles.SPATIAL_ACTION_CALIBRATE_STEP)
    }

    fun spatialRecenter() {
        if (!requireHostManaged()) return
        ensureAttached().spatialAction(HubBundles.SPATIAL_ACTION_RECENTER)
    }

    fun spatialMode(mode: SpatialMode) {
        if (!requireHostManaged()) return
        val action = when (mode) {
            SpatialMode.OFF -> HubBundles.SPATIAL_ACTION_OFF
            SpatialMode.FIXED -> HubBundles.SPATIAL_ACTION_FIXED
            SpatialMode.HEAD_TRACKING -> HubBundles.SPATIAL_ACTION_HEAD_TRACKING
        }
        ensureAttached().spatialAction(action)
    }

    fun earAutomationChanged() {
        val client = hubClient ?: return
        client.setEarAutomation(DeviceRepository.state.value.earAutomation)
    }

    fun reconnect() {
        val state = DeviceRepository.state.value
        if (!state.hostManaged || state.address.isBlank()) {
            DeviceRepository.start()
        } else {
            ensureAttached().requestHostReconnect()
        }
    }

    private fun requireHostManaged(): Boolean {
        val state = DeviceRepository.state.value
        if (state.hostManaged && state.address.isNotBlank()) return true
        DeviceRepository.message(R.string.connect_earbuds_first)
        return false
    }

    private fun ensureAttached(): HubClient {
        hubClient?.let { return it }
        synchronized(lock) {
            hubClient?.let { return it }
            val app = DeviceRepository.app
            val client = HubClient(app, ::lid)
            popup = PopupController(app) { preview, island, onResult ->
                client.requestPopup(preview, island, onResult)
            }
            hubClient = client
            scope.launch {
                DeviceRepository.state
                    .map { Triple(it.address, it.model, it.firmware) to it.hostManaged }
                    .distinctUntilChanged()
                    .collect { (device, managed) ->
                        if (managed && device.first.isNotBlank() && device.second.isNotBlank() && device.third.isNotBlank()) {
                            client.syncStoredSpatialCalibration(device.first, device.second, device.third)
                        }
                    }
            }
            return client
        }
    }

    private fun lid(event: Int, presentation: Int) {
        lidHandler.post {
            when (event) {
                HubBundles.LID_EVENT_OPENED -> {
                    DeviceRepository.update { it.copy(lidOpen = true) }
                    DeviceRepository.log(strings(R.string.lid_verified_open))
                    popup?.onLidOpened(presentation)
                }
                HubBundles.LID_EVENT_CONFIRMED -> {
                    DeviceRepository.log(strings(R.string.lid_open_stable))
                }
                HubBundles.LID_EVENT_CLOSED -> {
                    DeviceRepository.update { it.copy(lidOpen = false) }
                    DeviceRepository.log(strings(R.string.lid_verified_closed))
                    popup?.close(animated = true)
                }
            }
            DeviceRepository.saveDiagnostics()
        }
    }
}
