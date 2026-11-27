package com.hyper.podsrx.protocol

/**
 * Pure policy for the host-owned AACP session: connection gating, handshake sequence,
 * silent-handshake watchdog, and reconnect backoff.
 */
object AacpSessionPolicy {
    const val AUDIO_WAIT_MS = 3_000L
    const val ROUTE_RECHECK_MS = 5_000L
    const val CONNECT_TIMEOUT_MS = 12_000L
    const val HANDSHAKE_STEP_DELAY_MS = 200L
    const val SILENT_HANDSHAKE_MS = 5_000L
    const val SILENT_RETRIES = 3
    const val QUICK_RETRY_MS = 2_000L
    const val QUICK_ATTEMPTS = 2

    enum class Gate { CONNECT, WAIT_AUDIO, WAIT_ROUTE, WAIT_LINK, STOP }

    data class GateInput(
        val hostEnabled: Boolean,
        val bound: Boolean,
        val bonded: Boolean,
        val bluetoothEnabled: Boolean,
        val aclUp: Boolean,
        val audioUp: Boolean,
        val linkedAtMs: Long,
        val nowMs: Long,
        val competingOutput: Boolean,
        val inCall: Boolean,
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
        if (!input.audioUp) {
            val remaining = input.linkedAtMs + AUDIO_WAIT_MS - input.nowMs
            return if (remaining > 0L) {
                GateDecision(Gate.WAIT_AUDIO, remaining)
            } else {
                GateDecision(Gate.WAIT_ROUTE, ROUTE_RECHECK_MS)
            }
        }
        return GateDecision(Gate.CONNECT, 0L)
    }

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
