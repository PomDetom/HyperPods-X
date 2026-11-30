package com.hyper.podsrx.device

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.DiagnosticLog
import com.hyper.podsrx.hook.HeadsetModels
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.hook.HubWire
import com.hyper.podsrx.hook.LogRedactor
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.UiText
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.i18n.text
import com.hyper.podsrx.protocol.Battery
import com.hyper.podsrx.protocol.BatteryLedger
import com.hyper.podsrx.protocol.ControlCommands
import com.hyper.podsrx.protocol.Event
import com.hyper.podsrx.protocol.Reading
import com.hyper.podsrx.protocol.WearState
import com.hyper.podsrx.protocol.content
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

data class PodsState(
    val name: String = "AirPods", val address: String = "", val model: String = "", val firmware: String = "",
    val status: UiText = text(R.string.ready_to_connect), val connected: Boolean = false, val running: Boolean = false,
    val framework: UiText = text(R.string.waiting_module_service), val frameworkApi: Int = 0,
    val batteries: Map<Int, Reading> = emptyMap(), val controls: Map<Int, List<Int>> = emptyMap(),
    val pending: Set<Int> = emptySet(), val message: String = "", val identityReady: Boolean = false,
    @param:StringRes val messageCode: Int = 0, val messageControl: Int? = null,
    val messageText: UiText = text(""), val messageRevision: Long = 0,
    val broadcasts: Int = 0, val trustedBroadcasts: Int = 0, val popupEnabled: Boolean = true,
    val earAutomation: Boolean = false, val lastPacket: Long = 0, val log: List<String> = emptyList()
    ,val equalizer: List<Int>? = null, val proximityCandidates: Int = 0, val identityMatches: Int = 0
    ,val cardStatus: List<Int> = emptyList()
    ,val connectionPopup: Boolean = true
    ,val autoConnect: Boolean = true
    ,val lidOpen:Boolean?=null
    ,val nativePopupStatus:UiText=text(R.string.waiting_native_popup)
    ,val batteryAlerts:Boolean=true
    ,val spatial:SpatialState=SpatialState()
    ,val localName:String=""
    ,val wearing:Event.Wearing?=null
    ,val earDetectionStatus: UiText = text(R.string.waiting_wearing_report)
    ,val conversation:ConversationState=ConversationState()
    ,val adaptiveTarget:Int?=null
    ,val controlRefreshUntil:Long=0L
    ,val product:Int=-1
    ,val hostManaged:Boolean=true
    ,val hub:HubBundles.State?=null
    ,val hubStatus: UiText = text(R.string.hub_disconnected)
    /** Process to component to "" when its hook installed, or the failure's class name. */
    ,val hostCapabilities:Map<String,Map<String,String>> = emptyMap()
) {
    val displayName:String get()=localName.ifBlank{name}
    val headset:HeadsetModels.Model get()=HeadsetModels.of(model,product)
    /** The hub's link and the scan it runs, for the diagnostics page. */
    fun hubSummary(strings: Strings):String = hub?.let{h->"${hubStatus.resolve(strings)} · "+when(h.scanMode){
        HubBundles.SCAN_LIVE->strings(R.string.scan_live);HubBundles.SCAN_IDLE->strings(R.string.scan_power_saving);else->strings(R.string.scan_stopped)}}?:hubStatus.resolve(strings)
}
object DeviceRepository {
    private val strings get() = app.stringResolver()
    lateinit var app: Application
        private set
    private val mutable = MutableStateFlow(PodsState())
    val state = mutable.asStateFlow()
    /** App pages on screen; the spatial bridge follows the host only while one is. */
    val pagesVisible = MutableStateFlow(0)
    private val foregroundHandler = Handler(Looper.getMainLooper())
    private val foregroundHeartbeat = object : Runnable {
        override fun run() {
            if (pagesVisible.value <= 0) return
            FrameworkBridge.publish()
            foregroundHandler.postDelayed(this, 5_000)
        }
    }
    fun pageVisible(visible:Boolean) {
        pagesVisible.update{(it+if(visible)1 else -1).coerceAtLeast(0)}
        FrameworkBridge.publish()
        foregroundHandler.removeCallbacks(foregroundHeartbeat)
        if (pagesVisible.value > 0) foregroundHandler.postDelayed(foregroundHeartbeat, 5_000)
        if(visible){PodsService.refreshHubDiagnostics()}
    }
    fun initialize(application: Application) {
        app = application
        val p = app.getSharedPreferences("app", Context.MODE_PRIVATE)
        val address = p.getString("address", "")!!
        val hostManaged = p.getBoolean("host_managed", true)
        update { it.copy(address = address, name = p.getString("name", "AirPods")!!,
            model = p.getString("model", "")!!, running = address.isNotBlank() && hostManaged,
            popupEnabled = p.getBoolean("popup",true), earAutomation = p.getBoolean("earAutomation",false),connectionPopup=p.getBoolean("connectionPopup",true),autoConnect=p.getBoolean("autoConnect",true),batteryAlerts=p.getBoolean("batteryAlerts",true),hostManaged=hostManaged,product=p.getInt("product",-1)) }
        // The case advertises its status even with the lid closed, so readings are never restored from disk.
        app.deleteSharedPreferences("battery_history")
    }
    fun update(block: (PodsState) -> PodsState) { mutable.update(block) }
    fun message(value: String) = message(text(value))
    fun message(value: UiText) {
        val rendered = value.resolve(strings)
        update { it.copy(message = rendered, messageCode = value.resource, messageControl = null,
            messageText = value, messageRevision = it.messageRevision + 1) }
        log(rendered)
        saveDiagnostics()
    }
    fun message(@StringRes code: Int, vararg arguments: Any?, control: Int? = null) {
        val rendered = text(code, *arguments).resolve(strings)
        update { it.copy(message = rendered, messageCode = code, messageControl = control,
            messageText = text(code, *arguments), messageRevision = it.messageRevision + 1) }
        log(rendered)
        saveDiagnostics()
    }
    fun log(text: String) {
        DiagnosticLog.i("HyperPods-X", text)
        val clean = LogRedactor.limitUtf8(LogRedactor.redact(text), 7500)
        update { it.copy(log = (it.log + clean).takeLast(30)) }
    }
    // The Bluetooth host scans for the app, so only the control channel needs a permission.
    fun permissionsGranted() = ContextCompat.checkSelfPermission(app,Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    @Suppress("MissingPermission")
    fun refreshLocalName() {
        val address=state.value.address
        if(address.isBlank()||ContextCompat.checkSelfPermission(app,Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)return
        val name=runCatching{app.getSystemService(BluetoothManager::class.java).adapter?.getRemoteDevice(address)?.alias.orEmpty()}.getOrNull()?:return
        update{if(it.address==address)it.copy(localName=name)else it}
    }
    suspend fun rename(name: String): Boolean {
        val cleaned = name.trim()
        val address = state.value.address
        if (cleaned.isEmpty() || cleaned.length > HubWire.MAX_ALIAS_LENGTH || address.isBlank() || !permissionsGranted()) return false
        if (!PodsService.setAlias(address, cleaned)) {
            message(R.string.rename_failed)
            return false
        }
        update { if (it.address == address) it.copy(localName = cleaned) else it }
        FrameworkBridge.publish()
        return true
    }
    @Suppress("MissingPermission")
    fun candidates(): List<BluetoothDevice> {
        if (!permissionsGranted()) return emptyList()
        return app.getSystemService(BluetoothManager::class.java).adapter?.bondedDevices.orEmpty().filter { d ->
            d.uuids.orEmpty().any { it.uuid.toString().equals("74ec2172-0bad-4d01-8f77-997b2be0722a",true) }
        }
    }
    @Suppress("MissingPermission")
    fun bind(device: BluetoothDevice) {
        app.getSharedPreferences("app",Context.MODE_PRIVATE).edit().putString("address",device.address).putString("name",device.name ?: "AirPods").putBoolean("host_managed",true).remove("model").remove("product").apply()
        update { PodsState(name=device.name ?: "AirPods", address=device.address, running=true, framework=it.framework,frameworkApi=it.frameworkApi,popupEnabled=it.popupEnabled,earAutomation=it.earAutomation,connectionPopup=it.connectionPopup,autoConnect=it.autoConnect,batteryAlerts=it.batteryAlerts,hostManaged=true,hub=it.hub,hubStatus=it.hubStatus,hostCapabilities=it.hostCapabilities) }
        refreshLocalName()
        FrameworkBridge.publish()
        PodsService.enableHostManagement()
    }
    fun start() {
        if (!permissionsGranted()) { message(R.string.grant_nearby_permission); return }
        if (state.value.address.isEmpty()) {
            val devices = candidates()
            if (devices.size == 1) { bind(devices.single()); return }
            message(if (devices.isEmpty()) R.string.pair_airpods_first else R.string.choose_airpods_to_manage); return
        }
        app.getSharedPreferences("app",Context.MODE_PRIVATE).edit().putBoolean("host_managed",true).apply()
        update { it.copy(hostManaged = true, running = true) }
        FrameworkBridge.publish()
        PodsService.enableHostManagement()
    }
    fun stop() {
        app.getSharedPreferences("app",Context.MODE_PRIVATE).edit().putBoolean("host_managed",false).apply()
        update {
            it.copy(
                hostManaged = false,
                running = false,
                connected = false,
                status = text(R.string.earbud_service_stopped),
                batteries = emptyMap(),
                controls = emptyMap(),
                equalizer = null,
                pending = emptySet(),
                adaptiveTarget = null,
                controlRefreshUntil = 0L,
                wearing = null,
                earDetectionStatus = text(R.string.earbud_service_stopped),
                spatial = SpatialState(),
                conversation = ConversationState(),
            )
        }
        FrameworkBridge.publish()
        PodsService.disableHostManagement()
    }
    fun setPopup(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("popup",enabled).apply(); update{it.copy(popupEnabled=enabled)}; FrameworkBridge.publish()
    }
    fun setConnectionPopup(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("connectionPopup",enabled).apply();update{it.copy(connectionPopup=enabled)};FrameworkBridge.publish()
    }
    fun setAutoConnect(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("autoConnect",enabled).apply();update{it.copy(autoConnect=enabled)};FrameworkBridge.publish()
    }
    fun setBatteryAlerts(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("batteryAlerts",enabled).apply();update{it.copy(batteryAlerts=enabled)};FrameworkBridge.publish()
    }
    /** The verified advertisement names the product before the first AACP session of this run. */
    fun product(id:Int) {
        if(state.value.product==id)return
        app.getSharedPreferences("app",0).edit().putInt("product",id).apply();update{it.copy(product=id)};FrameworkBridge.publish()
    }
    /** Persists the confirmed AACP model number across App stops and host restarts. */
    fun model(value:String) {
        if(value.isBlank()||state.value.model==value)return
        app.getSharedPreferences("app",0).edit().putString("model",value).apply();update{it.copy(model=value)};FrameworkBridge.publish()
    }
    fun setEarAutomation(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("earAutomation",enabled).apply(); update{it.copy(earAutomation=enabled)}
        FrameworkBridge.publish()
        PodsService.earAutomationChanged()
    }
    /** Merges by the rules shared with the Bluetooth host; see [BatteryLedger.merged]. */
    fun batteries(values:List<Battery>, precise:Boolean, control:Boolean=false) {
        val now=System.currentTimeMillis()
        var changed=false
        update { s ->
            val result=BatteryLedger.merged(s.batteries,values,precise,control,now)
            changed=result.content()!=s.batteries.content()
            s.copy(batteries=result)
        }
        // A repeat only refreshes the times.
        if(changed)saveDiagnostics()
    }
    /**
     * Takes the hub's merged readings, lid and counters; the hub hears the advertisements and ages
     * the readings. Its times are on the host's elapsed clock and become wall times here.
     */
    fun hub(h:HubBundles.State) {
        val offset=System.currentTimeMillis()-android.os.SystemClock.elapsedRealtime()
        val readings=h.readings.mapValues{it.value.copy(updated=it.value.updated+offset)}
        update { s ->
            val match = h.address.equals(s.address, true)
            val base = s.copy(
                hub = h,
                batteries = if (match) readings else s.batteries,
                lidOpen = when (h.lid) { HubBundles.LID_OPEN -> true; HubBundles.LID_CLOSED -> false; else -> null },
                broadcasts = h.broadcasts,
                trustedBroadcasts = h.trusted,
                proximityCandidates = h.candidates,
                identityMatches = h.matches,
                running = if (match) h.hostOwned else s.running,
                hostManaged = if (match) h.hostOwned else s.hostManaged,
                identityReady = if (match) (h.matches > 0 || h.trusted > 0 || h.control.connected || s.identityReady) else s.identityReady,
            )
            if (h.hostOwned && match) {
                val c = h.control
                val refreshing = !c.connected && c.refreshUntil > android.os.SystemClock.elapsedRealtime()
                val keepState = c.connected || refreshing
                val hostControls = c.controls.mapValues { (_, arr) -> arr.toList() }
                val primaryWear = WearState.fromWire(h.wearPrimary)
                val secondaryWear = WearState.fromWire(h.wearSecondary)
                val wear = if (primaryWear != null && secondaryWear != null) {
                    Event.Wearing(primaryWear, secondaryWear)
                } else when (c.wearCount) {
                    2 -> Event.Wearing(WearState.IN_EAR, WearState.IN_EAR)
                    1 -> Event.Wearing(WearState.IN_EAR, WearState.OUT_OF_EAR)
                    0 -> Event.Wearing(WearState.OUT_OF_EAR, WearState.OUT_OF_EAR)
                    else -> null
                }
                val hostEarStatus = when (h.earDetectionStatus) {
                    HubBundles.EAR_STATUS_DISABLED -> text(R.string.ear_detection_disabled)
                    HubBundles.EAR_STATUS_WAITING_WEARING -> text(R.string.waiting_wearing_report)
                    HubBundles.EAR_STATUS_IN_CALL -> text(R.string.no_media_control_during_calls)
                    HubBundles.EAR_STATUS_WRONG_ROUTE -> text(R.string.switch_media_to_airpods)
                    HubBundles.EAR_STATUS_READY -> text(R.string.ear_detection_ready)
                    else -> text(R.string.waiting_control_connection)
                }
                val conv = h.conversation
                val convDescription = when {
                    conv.ducking -> text(R.string.speaking)
                    conv.active -> text(R.string.speaking_wait_controllable_media)
                    c.connected -> text(R.string.conversation_wait_real_event)
                    else -> text(R.string.waiting_control_connection)
                }
                val hostSpatial = h.spatial
                val spatialNotice = when (hostSpatial.noticeCode) {
                    HubBundles.SPATIAL_NOTICE_CALIBRATE_FIRST -> text(R.string.calibrate_first)
                    HubBundles.SPATIAL_NOTICE_CONNECT_AND_WEAR_BOTH -> text(R.string.connect_and_wear_both)
                    HubBundles.SPATIAL_NOTICE_EARBUD_TIMEOUT -> text(R.string.earbud_response_timeout)
                    HubBundles.SPATIAL_NOTICE_MOTION_UNAVAILABLE -> text(R.string.motion_unavailable)
                    HubBundles.SPATIAL_NOTICE_CALIBRATION_SAVED -> text(R.string.calibration_saved)
                    HubBundles.SPATIAL_NOTICE_CALIBRATION_CANCELLED -> text(R.string.calibration_cancelled)
                    HubBundles.SPATIAL_NOTICE_CALIBRATION_INSUFFICIENT -> text(R.string.calibration_motion_insufficient)
                    HubBundles.SPATIAL_NOTICE_CALIBRATION_INCONSISTENT -> text(R.string.calibration_inconsistent)
                    HubBundles.SPATIAL_NOTICE_RECENTERED -> text(R.string.recentered)
                    HubBundles.SPATIAL_NOTICE_TRACKING_STOPPED -> text(R.string.tracking_stopped_removed)
                    HubBundles.SPATIAL_NOTICE_KEEP_CONNECTED -> text(R.string.keep_earbuds_connected)
                    HubBundles.SPATIAL_NOTICE_SELECT_EARBUDS_END_CALL -> text(R.string.select_earbuds_and_end_call)
                    HubBundles.SPATIAL_NOTICE_SYSTEM_SPATIAL_DISABLED -> text(R.string.system_spatial_disabled)
                    HubBundles.SPATIAL_NOTICE_MOTION_INTERRUPTED -> text(R.string.motion_stream_interrupted)
                    HubBundles.SPATIAL_NOTICE_ENABLE_FAILED -> hostSpatial.noticeDetail.takeIf { it.isNotBlank() }?.let(::text)
                        ?: text(R.string.enable_failed_retry)
                    else -> text("")
                }
                base.copy(
                    connected = c.connected,
                    model = h.model.ifBlank { c.model.ifBlank { s.model } },
                    name = c.name.ifBlank { s.name },
                    firmware = c.firmware.ifBlank { s.firmware },
                    controls = if (keepState) hostControls else emptyMap(),
                    equalizer = if (keepState) h.equalizer?.toList() else null,
                    pending = if (keepState) h.pending.toSet() else emptySet(),
                    adaptiveTarget = if (c.connected && h.adaptiveTarget in 0..100) h.adaptiveTarget else null,
                    controlRefreshUntil = if (keepState) c.refreshUntil else 0L,
                    wearing = if (c.connected) wear else null,
                    earDetectionStatus = hostEarStatus,
                    spatial = s.spatial.copy(
                        capable = hostSpatial.capable,
                        available = hostSpatial.available,
                        enabled = hostSpatial.enabled,
                        route = hostSpatial.route,
                        compatible = hostSpatial.compatible,
                        bridge = hostSpatial.bridge,
                        headAvailable = hostSpatial.headAvailable,
                        actualMode = hostSpatial.actualMode,
                        desiredMode = hostSpatial.desiredMode,
                        nativeActive = hostSpatial.nativeActive,
                        status = hostSpatial.status,
                        calibrated = hostSpatial.calibrated,
                        calibrationMode = hostSpatial.calibrationMode,
                        calibrationPreparing = hostSpatial.calibrationPreparing,
                        calibrationStep = hostSpatial.calibrationStep,
                        collecting = hostSpatial.collecting,
                        motionActive = hostSpatial.motionActive,
                        trackingRequested = hostSpatial.trackingRequested,
                        trackingStarting = hostSpatial.trackingStarting,
                        stopping = hostSpatial.stopping,
                        packets = hostSpatial.packets,
                        poses = hostSpatial.poses,
                        rate = hostSpatial.rate,
                        notice = spatialNotice,
                        modeChanging = hostSpatial.pending,
                        requestedMode = when {
                            hostSpatial.pending -> s.spatial.requestedMode
                            hostSpatial.trackingStarting -> SpatialMode.HEAD_TRACKING
                            else -> null
                        },
                    ),
                    conversation = s.conversation.copy(
                        description = convDescription,
                        mode = "tracks",
                        active = conv.active,
                        ducking = conv.ducking,
                        players = conv.players,
                        audioSource = conv.audioSource,
                        subtype = conv.subtype,
                        rawStatus = conv.rawStatus,
                        events = conv.events,
                        starts = conv.starts,
                        ends = conv.ends,
                        mediaPhase = conv.mediaPhase,
                        mediaStatus = conv.mediaStatus,
                    ),
                    status = when {
                        c.connected -> text(R.string.earbud_control_connected)
                        refreshing -> text(R.string.reading_settings)
                        else -> text(R.string.waiting_earbuds)
                    },
                )
            } else if (match) {
                base.copy(connected = false, controls = emptyMap(), equalizer = null, pending = emptySet(),
                    adaptiveTarget = null, controlRefreshUntil = 0L, wearing = null,
                    earDetectionStatus = text(R.string.earbud_service_stopped),
                    status = text(R.string.earbud_service_stopped),
                    spatial = SpatialState(),
                    conversation = ConversationState())
            } else {
                base
            }
        }
        if (h.model.isNotBlank() && h.address.equals(state.value.address, true)) model(h.model)
        if (h.product >= 0) product(h.product)
        saveDiagnostics()
    }
    fun onHostCommandResult(result: HubBundles.CommandResult) {
        val currentGeneration = state.value.hub?.sessionGeneration ?: 0L
        if (result.sessionGeneration > 0L && currentGeneration > 0L && result.sessionGeneration != currentGeneration) return
        val title = Controls.all.find { it.id == result.id }?.titleRes
            ?: if (result.id == ControlCommands.EQUALIZER) R.string.equalizer else R.string.settings
        when (result.status) {
            HubBundles.CommandResult.ACCEPTED -> {
                update { it.copy(message = "", messageCode = 0, messageControl = null, messageText = text("")) }
                log("Host control accepted: id=0x${result.id.toString(16)} token=${result.token} gen=${result.sessionGeneration}")
            }
            HubBundles.CommandResult.CONFIRMED -> {
                update { it.copy(message = "", messageCode = 0, messageControl = null, messageText = text("")) }
                log("Host control confirmed: id=0x${result.id.toString(16)} token=${result.token} gen=${result.sessionGeneration}")
            }
            HubBundles.CommandResult.UNCHANGED -> Unit
            HubBundles.CommandResult.TIMEOUT -> message(R.string.setting_unconfirmed, text(title), control = result.id)
            HubBundles.CommandResult.REJECTED -> when (result.reason) {
                HubBundles.CommandResult.REASON_NOT_CONNECTED -> message(R.string.control_not_connected)
                HubBundles.CommandResult.REASON_READING_BACK -> message(R.string.reading_settings_wait)
                HubBundles.CommandResult.REASON_ADAPTIVE_NOT_READY -> message(R.string.wait_adaptive_readback)
                HubBundles.CommandResult.REASON_MODE_WHILE_ADAPTIVE -> message(R.string.wait_noise_command)
                HubBundles.CommandResult.REASON_NOT_ADAPTIVE -> message(R.string.select_adaptive_before_adjusting)
                else -> message(R.string.setting_not_writable)
            }
            else -> message(R.string.setting_send_failed, result.reason.ifBlank { "host" }, control = result.id)
        }
        saveDiagnostics()
    }
    fun batterySummary():String = listOf(4 to strings(R.string.left),2 to strings(R.string.right),8 to strings(R.string.case_short)).joinToString(" · ") { (id,label) ->
        val b=state.value.batteries[id]
        "${label} ${b?.level?.let { "${if(b.precise) "" else strings(R.string.approximately)}${it}%" } ?: "—"}"
    }
    fun diagnosticSnapshot(): JSONObject {
        val s=state.value
        return JSONObject().put("name",s.name).put("model",s.model).put("firmware",s.firmware)
                .put("status",s.status.resolve(strings)).put("connected",s.connected).put("framework",s.framework.resolve(strings)).put("frameworkApi",s.frameworkApi)
                .put("identityReady",s.identityReady).put("broadcasts",s.broadcasts).put("trustedBroadcasts",s.trustedBroadcasts)
                .put("proximityCandidates",s.proximityCandidates).put("identityMatches",s.identityMatches).put("cardStatus",s.cardStatus.joinToString(","))
                .put("lidOpen",s.lidOpen)
                .put("nativePopupStatus",s.nativePopupStatus.resolve(strings)).put("batteryAlerts",s.batteryAlerts).put("autoConnect",s.autoConnect)
                .put("earAutomation",s.earAutomation).put("earDetectionStatus",s.earDetectionStatus.resolve(strings))
                .put("wearingPrimary",s.wearing?.primary?.name).put("wearingSecondary",s.wearing?.secondary?.name)
                .put("spatial",s.spatial.diagnostic(strings))
                .put("conversation",s.conversation.diagnostic(strings))
                .put("equalizer",s.equalizer?.joinToString(","))
                .put("battery",batterySummary()).put("controls",JSONObject(s.controls.mapKeys{it.key.toString()}.mapValues{it.value.joinToString(",")}))
                .put("pending",s.pending.joinToString(",")).put("message",s.message).put("log",s.log.joinToString("\n"))
                .put("adaptiveTarget",s.adaptiveTarget)
                .put("controlRefreshUntil",s.controlRefreshUntil)
                .put("hubStatus",s.hubStatus.resolve(strings)).put("hub",s.hub?.let{hubDiagnostic(it)})
                .put("hostCapabilities",JSONObject(s.hostCapabilities.mapValues{JSONObject(it.value)}))
    }
    /** What the hub holds, side by side with the app's own readings while both paths run. */
    private fun hubDiagnostic(h:HubBundles.State):JSONObject = JSONObject()
        .put("appAlive",h.appAlive).put("hostOwned",h.hostOwned).put("sessionGeneration",h.sessionGeneration)
        .put("controlConnected",h.control.connected).put("replaceSystemPopup",h.replaceSystemPopup)
        .put("lid",h.lid).put("product",h.product).put("scanMode",h.scanMode)
        .put("batteries",h.readings.entries.joinToString(" "){(id,r)->"${id}:${r.level}${if(r.charging)"+" else ""}${if(r.control)"c" else ""}"})
        .put("broadcasts",h.broadcasts).put("trusted",h.trusted).put("candidates",h.candidates).put("matches",h.matches)
    // A burst of events, such as a reconnect's readback, writes the snapshot once.
    private const val DIAGNOSTICS_DELAY_MS=1500L
    private val diagnosticsWriter=Executors.newSingleThreadScheduledExecutor{Thread(it,"diagnostics").apply{isDaemon=true}}
    private var pendingDiagnostics:ScheduledFuture<*>?=null
    /** Writes the snapshot within [DIAGNOSTICS_DELAY_MS], off the caller's thread. */
    fun saveDiagnostics() = synchronized(diagnosticsWriter) {
        if(pendingDiagnostics?.isDone==false)return@synchronized
        pendingDiagnostics=diagnosticsWriter.schedule({writeDiagnostics()},DIAGNOSTICS_DELAY_MS,TimeUnit.MILLISECONDS)
    }
    /** Writes now on this thread: the service stopping, an export, or a crash. */
    fun flushDiagnostics() {
        synchronized(diagnosticsWriter){pendingDiagnostics?.cancel(false);pendingDiagnostics=null}
        writeDiagnostics()
    }
    @Synchronized private fun writeDiagnostics() {
        runCatching {
            val json=diagnosticSnapshot()
            val file=android.util.AtomicFile(File(app.filesDir,"diagnostics.json"))
            val output=file.startWrite()
            try {output.write(json.toString(2).toByteArray());file.finishWrite(output)}
            catch(error:Exception){file.failWrite(output);throw error}
        }
    }
}
