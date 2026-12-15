package com.hyper.podsrx.protocol

/**
 * Pure policy for the host-owned AACP session: connection gating, handshake sequence,
 * silent-handshake watchdog, and reconnect backoff.
 */
object AacpSessionPolicy {
    const val AUDIO_WAIT_MS = 3_000L
    const val AUDIO_LOSS_GRACE_MS = 2_000L
    // L2CAP EOF can precede both the ACL and A2DP disconnect broadcasts.
    const val REOPEN_SETTLE_MS = 500L
    const val ROUTE_RECHECK_MS = 5_000L
    const val CONNECT_TIMEOUT_MS = 12_000L
    const val HANDSHAKE_STEP_DELAY_MS = 200L
    const val SILENT_HANDSHAKE_MS = 5_000L
    const val SILENT_RETRIES = 3
    const val QUICK_RETRY_MS = 2_000L
    const val QUICK_ATTEMPTS = 2

    enum class Gate { CONNECT, WAIT_AUDIO, WAIT_ROUTE, WAIT_LINK, STOP }

    /** Per bound headset. An active SCO call can keep an existing channel, never open one. */
    class AudioLink {
        var a2dp = false
            private set
        var sco = false
            private set
        val canOpen get() = a2dp && !sco
        val hasAudio get() = a2dp || sco
        private var releaseAt: Long? = null

        /** Schedule once on loss. Duplicate disconnects must not extend the grace period. */
        fun update(a2dp: Boolean, sco: Boolean, nowMs: Long): Boolean {
            val hadAudio = hasAudio
            this.a2dp = a2dp
            this.sco = sco
            if (hasAudio) releaseAt = null
            if (!hadAudio || hasAudio) return false
            releaseAt = nowMs + AUDIO_LOSS_GRACE_MS
            return true
        }

        fun shouldRelease(nowMs: Long): Boolean = releaseAt?.let { nowMs >= it } ?: false

        fun reset() {
            a2dp = false
            sco = false
            releaseAt = null
        }
    }

    data class GateInput(
        val hostEnabled: Boolean,
        val bound: Boolean,
        val bonded: Boolean,
        val bluetoothEnabled: Boolean,
        val aclUp: Boolean,
        val mediaReady: Boolean,
        val linkedAtMs: Long,
        val nowMs: Long,
        val competingOutput: Boolean,
        val inCall: Boolean,
        val reopenAtMs: Long = 0L,
    )

    data class GateDecision(val gate: Gate, val delayMs: Long)

    fun evaluateGate(input: GateInput): GateDecision {
        if (!input.hostEnabled || !input.bound || !input.bonded || !input.bluetoothEnabled) {
            return GateDecision(Gate.STOP, 0L)
        }
        if (!input.aclUp) {
            return GateDecision(Gate.WAIT_LINK, 0L)
        }
        if (input.competingOutput || input.inCall) {
            return GateDecision(Gate.WAIT_ROUTE, ROUTE_RECHECK_MS)
        }
        if (!input.mediaReady) {
            val remaining = input.linkedAtMs + AUDIO_WAIT_MS - input.nowMs
            return if (remaining > 0L) {
                GateDecision(Gate.WAIT_AUDIO, remaining)
            } else {
                GateDecision(Gate.WAIT_ROUTE, ROUTE_RECHECK_MS)
            }
        }
        if (input.nowMs < input.reopenAtMs) {
            return GateDecision(Gate.WAIT_ROUTE, input.reopenAtMs - input.nowMs)
        }
        return GateDecision(Gate.CONNECT, 0L)
    }

    /** Both checks are live queries for the bound device. A stale broadcast cannot authorize paging. */
    fun confirmTransport(classicConnected: Boolean, mediaConnected: Boolean): GateDecision =
        if (classicConnected && mediaConnected) GateDecision(Gate.CONNECT, 0L)
        else GateDecision(Gate.WAIT_ROUTE, ROUTE_RECHECK_MS)

    fun handshakeFrames(): List<ByteArray> = listOf(
        Aacp.handshake,
        Aacp.features(),
        Aacp.notifications(),
        Aacp.keyRequest(1),
        Aacp.keyRequest(4),
    )

    fun shouldCloseSilent(receivedAny: Boolean, settled: Boolean, silentRetries: Int): Boolean =
        !receivedAny || (!settled && silentRetries < SILENT_RETRIES)

    fun nextRetryDelayMs(wasSilent: Boolean, silentRetries: Int, attempts: Int): Long? = when {
        wasSilent && silentRetries < SILENT_RETRIES -> QUICK_RETRY_MS shl silentRetries
        attempts < QUICK_ATTEMPTS -> QUICK_RETRY_MS
        else -> null
    }
}
