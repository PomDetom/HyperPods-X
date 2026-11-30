package com.hyper.podsrx.device

import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.UiText
import com.hyper.podsrx.i18n.text
import org.json.JSONObject

enum class SpatialMode { OFF, FIXED, HEAD_TRACKING }

data class SpatialState(
    val capable: Boolean = false,
    val available: Boolean = false,
    val enabled: Boolean = false,
    val can51: Boolean = false,
    val route: Boolean = false,
    val compatible: Boolean = false,
    val bridge: Boolean = false,
    val headAvailable: Boolean = false,
    val actualMode: Int = -2,
    val desiredMode: Int = -2,
    val nativeActive: Boolean = false,
    val status: String = "",
    val motionActive: Boolean = false,
    val motionStatus: String = "",
    val packets: Int = 0,
    val poses: Int = 0,
    val rate: Int = 0,
    val vector: List<Double> = emptyList(),
    val calibrated: Boolean = false,
    val calibrationStep: Int = 0,
    val collecting: Boolean = false,
    val testPlaying: Boolean = false,
    val testStatus: String = "",
    val selfTesting: Boolean = false,
    val acknowledgedService: Int = -1,
    val acknowledgementError: Long = 0,
    val sensorServices: String = "",
    val ownershipStatus: String = "",
    val trackingRequested: Boolean = false,
    val trackingStarting: Boolean = false,
    val stopping: Boolean = false,
    val calibrationMode: Boolean = false,
    val calibrationPreparing: Boolean = false,
    val notice: UiText = text(""),
    val modeChanging: Boolean = false,
    val requestedMode: SpatialMode? = null,
) {
    val mode: SpatialMode?
        get() = when {
            !bridge -> null
            compatible && nativeActive -> SpatialMode.HEAD_TRACKING
            compatible -> SpatialMode.FIXED
            else -> SpatialMode.OFF
        }

    fun diagnostic(strings: Strings) = JSONObject()
        .put("capable", capable)
        .put("available", available)
        .put("enabled", enabled)
        .put("can51", can51)
        .put("route", route)
        .put("compatible", compatible)
        .put("bridge", bridge)
        .put("headAvailable", headAvailable)
        .put("actualMode", actualMode)
        .put("desiredMode", desiredMode)
        .put("nativeActive", nativeActive)
        .put("status", status.ifBlank { strings(R.string.waiting_system_spatial) })
        .put("motionActive", motionActive)
        .put("motionStatus", motionStatus.ifBlank { strings(R.string.motion_not_started) })
        .put("packets", packets)
        .put("poses", poses)
        .put("rate", rate)
        .put("vector", vector.joinToString(","))
        .put("calibrated", calibrated)
        .put("calibrationStep", calibrationStep)
        .put("collecting", collecting)
        .put("testPlaying", testPlaying)
        .put("testStatus", testStatus.ifBlank { strings(R.string.spatial_test_description) })
        .put("selfTesting", selfTesting)
        .put("acknowledgedService", acknowledgedService)
        .put("acknowledgementError", acknowledgementError)
        .put("sensorServices", sensorServices)
        .put("ownershipStatus", ownershipStatus.ifBlank { strings(R.string.not_requested) })
        .put("trackingRequested", trackingRequested)
        .put("trackingStarting", trackingStarting)
        .put("stopping", stopping)
        .put("calibrationMode", calibrationMode)
        .put("calibrationPreparing", calibrationPreparing)
        .put("notice", notice.resolve(strings))
        .put("mode", mode?.name)
        .put("modeChanging", modeChanging)
        .put("requestedMode", requestedMode?.name)
}
