package com.hyper.podsrx.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AacpSessionPolicyTest {
    private fun baseInput(
        hostEnabled: Boolean = true,
        bound: Boolean = true,
        bonded: Boolean = true,
        bluetoothEnabled: Boolean = true,
        aclUp: Boolean = true,
        audioUp: Boolean = true,
        linkedAtMs: Long = 1_000L,
        nowMs: Long = 1_500L,
        competingOutput: Boolean = false,
        inCall: Boolean = false,
    ) = AacpSessionPolicy.GateInput(
        hostEnabled = hostEnabled,
        bound = bound,
        bonded = bonded,
        bluetoothEnabled = bluetoothEnabled,
        aclUp = aclUp,
        audioUp = audioUp,
        linkedAtMs = linkedAtMs,
        nowMs = nowMs,
        competingOutput = competingOutput,
        inCall = inCall,
    )

    @Test fun disabledUnboundUnbondedOrBluetoothOffStops() {
        assertEquals(AacpSessionPolicy.Gate.STOP, AacpSessionPolicy.evaluateGate(baseInput(hostEnabled = false)).gate)
        assertEquals(AacpSessionPolicy.Gate.STOP, AacpSessionPolicy.evaluateGate(baseInput(bound = false)).gate)
        assertEquals(AacpSessionPolicy.Gate.STOP, AacpSessionPolicy.evaluateGate(baseInput(bonded = false)).gate)
        assertEquals(AacpSessionPolicy.Gate.STOP, AacpSessionPolicy.evaluateGate(baseInput(bluetoothEnabled = false)).gate)
    }

    @Test fun linkAndAudioGatesWaitBeforeConnecting() {
        assertEquals(AacpSessionPolicy.Gate.WAIT_LINK, AacpSessionPolicy.evaluateGate(baseInput(aclUp = false)).gate)

        val waitAudio = AacpSessionPolicy.evaluateGate(baseInput(audioUp = false, linkedAtMs = 1_000L, nowMs = 2_200L))
        assertEquals(AacpSessionPolicy.Gate.WAIT_AUDIO, waitAudio.gate)
        assertEquals(1_800L, waitAudio.delayMs)

        val waitRouteAfterAudioWindow = AacpSessionPolicy.evaluateGate(baseInput(audioUp = false, linkedAtMs = 1_000L, nowMs = 4_000L))
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, waitRouteAfterAudioWindow.gate)
        assertEquals(AacpSessionPolicy.ROUTE_RECHECK_MS, waitRouteAfterAudioWindow.delayMs)
    }

    @Test fun competingOutputOrCallBlocksConnect() {
        val competing = AacpSessionPolicy.evaluateGate(baseInput(competingOutput = true))
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, competing.gate)
        assertEquals(AacpSessionPolicy.ROUTE_RECHECK_MS, competing.delayMs)

        val inCall = AacpSessionPolicy.evaluateGate(baseInput(inCall = true))
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, inCall.gate)
        assertEquals(AacpSessionPolicy.ROUTE_RECHECK_MS, inCall.delayMs)

        val ready = AacpSessionPolicy.evaluateGate(baseInput())
        assertEquals(AacpSessionPolicy.Gate.CONNECT, ready.gate)
        assertEquals(0L, ready.delayMs)
    }

    @Test fun handshakeFramesMatchExpectedInitializationSequence() {
        val frames = AacpSessionPolicy.handshakeFrames()
        assertEquals(5, frames.size)
        assertArrayEquals(Aacp.handshake, frames[0])
        assertArrayEquals(Aacp.features(), frames[1])
        assertArrayEquals(Aacp.notifications(), frames[2])
        assertArrayEquals(Aacp.keyRequest(1), frames[3])
        assertArrayEquals(Aacp.keyRequest(4), frames[4])
    }

    @Test fun silentWatchdogAndBackoffFollowRetryLimits() {
        assertTrue(AacpSessionPolicy.shouldCloseSilent(receivedAny = false, settled = false, silentRetries = 3))
        assertTrue(AacpSessionPolicy.shouldCloseSilent(receivedAny = true, settled = false, silentRetries = 2))
        assertFalse(AacpSessionPolicy.shouldCloseSilent(receivedAny = true, settled = false, silentRetries = 3))
        assertFalse(AacpSessionPolicy.shouldCloseSilent(receivedAny = true, settled = true, silentRetries = 0))

        assertEquals(2_000L, AacpSessionPolicy.nextRetryDelayMs(wasSilent = true, silentRetries = 0, attempts = 0))
        assertEquals(4_000L, AacpSessionPolicy.nextRetryDelayMs(wasSilent = true, silentRetries = 1, attempts = 0))
        assertEquals(8_000L, AacpSessionPolicy.nextRetryDelayMs(wasSilent = true, silentRetries = 2, attempts = 0))
        assertEquals(2_000L, AacpSessionPolicy.nextRetryDelayMs(wasSilent = true, silentRetries = 3, attempts = 1))
        assertNull(AacpSessionPolicy.nextRetryDelayMs(wasSilent = false, silentRetries = 0, attempts = 2))
    }
}
