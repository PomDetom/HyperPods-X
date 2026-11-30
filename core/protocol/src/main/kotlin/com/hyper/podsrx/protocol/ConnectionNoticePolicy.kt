package com.hyper.podsrx.protocol

/**
 * Coordinates automatic connection notices across lid openings, session readbacks, earbud battery
 * arrival, and A2DP availability without repeating a notice during the same opening or session.
 */
class ConnectionNoticePolicy {
    enum class Decision {
        SHOW,
        ALREADY_SHOWN,
        WAITING_PREREQUISITES,
        DISABLED,
        COOLDOWN,
    }

    companion object {
        const val COOLDOWN_MS = 10_000L
    }

    private var shownForSession = false
    private var batteriesReady = false
    private var audioReady = false
    private var lastAutomaticAtMs = Long.MIN_VALUE / 2

    @JvmOverloads
    fun onLidOpened(nowMs: Long, hasBattery: Boolean = true) {
        if (hasBattery) lastAutomaticAtMs = nowMs
    }

    fun onIslandRefreshed(nowMs: Long) {
        lastAutomaticAtMs = nowMs
    }

    fun onSessionOpened(wasReadback: Boolean, a2dpConnected: Boolean) {
        shownForSession = wasReadback
        batteriesReady = false
        audioReady = a2dpConnected
    }

    fun onSessionDisconnected() {
        batteriesReady = false
    }

    fun onBatteries(values: List<Battery>) {
        if (values.any { it.component in setOf(2, 4) && it.level != null && it.connected }) {
            batteriesReady = true
        }
    }

    fun onAudioChanged(connected: Boolean) {
        audioReady = connected
    }

    fun evaluate(enabled: Boolean, nowMs: Long): Decision {
        if (shownForSession) return Decision.ALREADY_SHOWN
        if (!batteriesReady || !audioReady) return Decision.WAITING_PREREQUISITES
        shownForSession = true
        if (!enabled) return Decision.DISABLED
        if (nowMs - lastAutomaticAtMs < COOLDOWN_MS) return Decision.COOLDOWN
        lastAutomaticAtMs = nowMs
        return Decision.SHOW
    }

    fun shouldShow(enabled: Boolean, nowMs: Long): Boolean = evaluate(enabled, nowMs) == Decision.SHOW

    fun reset() {
        shownForSession = false
        batteriesReady = false
        audioReady = false
        lastAutomaticAtMs = Long.MIN_VALUE / 2
    }
}
