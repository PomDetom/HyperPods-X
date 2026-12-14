package com.hyper.podsrx.protocol

/** One open dialog. Only the bound device's A2DP profile confirms a media connection. */
class PopupConnectionPolicy {
    enum class State { READY, CONNECTING, CONNECTED, FAILED }

    var state = State.READY
        private set
    private var deadline = 0L

    fun begin(now: Long): Boolean {
        if (state == State.CONNECTED || state == State.CONNECTING) return false
        state = State.CONNECTING
        deadline = now + TIMEOUT_MS
        return true
    }

    fun onProfile(connected: Boolean, connecting: Boolean, now: Long) {
        when {
            connected -> state = State.CONNECTED
            connecting -> {
                if (state == State.CONNECTED) state = State.READY
                if (state == State.READY) begin(now)
            }
            state == State.CONNECTED -> state = State.READY
            state == State.CONNECTING -> state = State.FAILED
        }
    }

    fun expire(now: Long) {
        if (state == State.CONNECTING && now >= deadline) state = State.FAILED
    }

    companion object {
        const val TIMEOUT_MS = 15_000L
    }
}
