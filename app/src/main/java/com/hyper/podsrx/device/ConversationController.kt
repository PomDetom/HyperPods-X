package com.hyper.podsrx.device

import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.UiText
import com.hyper.podsrx.i18n.text
import org.json.JSONObject

data class ConversationState(
    val description: UiText = text(R.string.conversation_experimental_wait),
    val mode: String = "tracks",
    val active: Boolean = false,
    val ducking: Boolean = false,
    val events: Long = 0,
    val wirePackets: Long = 0,
    val audioSource: Int = -1,
    val starts: Long = 0,
    val ends: Long = 0,
    val subtype: Int = -1,
    val rawStatus: Int = -1,
    val eventTime: Long = 0,
    val session: Long = 0,
    val mediaRequests: Long = 0,
    val mediaReleases: Long = 0,
    val players: Int = 0,
    val mediaPhase: String = "idle",
    val mediaStatus: String = "",
    val mediaSession: Long = 0,
    val playbackStopsWhileHeld: Long = 0,
    val eventReceivedAt: Long = 0,
    val eventQueueLatencyMs: Long = -1,
    val startSubmitLatencyMs: Long = -1,
    val startAckLatencyMs: Long = -1,
    val stopSubmitLatencyMs: Long = -1,
    val stopAckLatencyMs: Long = -1,
    val stopTimingSource: String = "",
) {
    fun diagnostic(strings: Strings) = JSONObject()
        .put("description", description.resolve(strings))
        .put("mode", mode)
        .put("active", active)
        .put("ducking", ducking)
        .put("events", events)
        .put("wirePackets", wirePackets)
        .put("audioSource", audioSource)
        .put("starts", starts)
        .put("ends", ends)
        .put("subtype", subtype)
        .put("rawStatus", rawStatus)
        .put("eventTime", eventTime)
        .put("session", session)
        .put("mediaRequests", mediaRequests)
        .put("mediaReleases", mediaReleases)
        .put("players", players)
        .put("mediaPhase", mediaPhase)
        .put("mediaStatus", mediaStatus)
        .put("mediaSession", mediaSession)
        .put("playbackStopsWhileHeld", playbackStopsWhileHeld)
        .put("eventReceivedAt", eventReceivedAt)
        .put("eventQueueLatencyMs", eventQueueLatencyMs)
        .put("startSubmitLatencyMs", startSubmitLatencyMs)
        .put("startAckLatencyMs", startAckLatencyMs)
        .put("stopSubmitLatencyMs", stopSubmitLatencyMs)
        .put("stopAckLatencyMs", stopAckLatencyMs)
        .put("stopTimingSource", stopTimingSource)
}
