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
        mediaReady: Boolean = true,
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
        mediaReady = mediaReady,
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

        val waitAudio = AacpSessionPolicy.evaluateGate(baseInput(mediaReady = false, nowMs = 2_200L))
        assertEquals(AacpSessionPolicy.Gate.WAIT_AUDIO, waitAudio.gate)
        assertEquals(1_800L, waitAudio.delayMs)

        val waitRouteAfterAudioWindow = AacpSessionPolicy.evaluateGate(baseInput(mediaReady = false, nowMs = 4_000L))
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, waitRouteAfterAudioWindow.gate)
        assertEquals(AacpSessionPolicy.ROUTE_RECHECK_MS, waitRouteAfterAudioWindow.delayMs)
    }

    @Test fun aclAndIdleHandsFreeCannotOpenOrReopenTheChannel() {
        val link = AacpSessionPolicy.AudioLink()
        fun gate() = AacpSessionPolicy.evaluateGate(baseInput(mediaReady = link.canOpen, nowMs = 30_000L)).gate
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, gate())
        assertFalse(link.update(a2dp = true, sco = false, nowMs = 10L))
        assertEquals(AacpSessionPolicy.Gate.CONNECT, gate())
        assertFalse(link.shouldRelease(60_000L))
        assertTrue(link.update(false, false, 61_000L))
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, gate())
        assertFalse(link.update(false, false, 62_000L))
        assertFalse(link.shouldRelease(62_999L))
        assertTrue(link.shouldRelease(63_000L))
    }

    @Test fun socketEofBeforeDisconnectBroadcastsCannotTriggerAPage() {
        // The phone retried 12 ms after EOF, before A2DP entered DISCONNECTING at +19 ms.
        val stale = baseInput().copy(reopenAtMs = 1_000L + AacpSessionPolicy.REOPEN_SETTLE_MS)
        fun gate(now: Long) = AacpSessionPolicy.evaluateGate(stale.copy(nowMs = now))
        assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, gate(1_012L).gate)
        assertEquals(488L, gate(1_012L).delayMs)
        assertEquals(1L, gate(1_499L).delayMs)
        val disconnected = stale.copy(nowMs = 1_500L, aclUp = false, mediaReady = false)
        assertEquals(AacpSessionPolicy.Gate.WAIT_LINK, AacpSessionPolicy.evaluateGate(disconnected).gate)
        assertEquals(AacpSessionPolicy.Gate.WAIT_AUDIO,
            AacpSessionPolicy.evaluateGate(disconnected.copy(aclUp = true)).gate)
        // A deliberate readback with an uninterrupted media link can proceed at the deadline.
        assertEquals(AacpSessionPolicy.Gate.CONNECT, gate(1_500L).gate)
    }

    @Test fun staleProfileOrMissingClassicTransportBlocksSocketEvenAfterSettle() {
        for ((classic, media) in listOf(false to true, true to false, false to false)) {
            val decision = AacpSessionPolicy.confirmTransport(classic, media)
            assertEquals(AacpSessionPolicy.Gate.WAIT_ROUTE, decision.gate)
            assertTrue(decision.delayMs > 0)
        }
        assertEquals(AacpSessionPolicy.Gate.CONNECT, AacpSessionPolicy.confirmTransport(true, true).gate)
    }

    @Test fun briefMediaLossAndStaleTimersDoNotCloseTheRestoredSession() {
        val link = AacpSessionPolicy.AudioLink()
        link.update(true, false, 0L)
        assertTrue(link.update(false, false, 100L))
        link.update(true, false, 500L)
        assertFalse(link.shouldRelease(2_100L))
        assertTrue(link.canOpen)
        assertTrue(link.update(false, false, 2_500L))
        link.update(true, false, 2_600L)
        assertTrue(link.update(false, false, 2_700L))
        assertFalse(link.shouldRelease(4_500L))
        assertTrue(link.shouldRelease(4_700L))
    }

    @Test fun activeCallKeepsAnExistingSessionButCannotStartOne() {
        val link = AacpSessionPolicy.AudioLink()
        link.update(true, false, 0L)
        link.update(false, false, 10L)
        link.update(false, true, 100L)
        assertFalse(link.canOpen)
        assertTrue(link.hasAudio)
        assertFalse(link.shouldRelease(5_000L))
        link.update(true, true, 6_000L)
        assertFalse(link.canOpen)
        assertFalse(link.update(true, false, 6_100L))
        assertTrue(link.canOpen)
        link.update(false, true, 6_200L)
        assertTrue(link.update(false, false, 7_000L))
        assertTrue(link.shouldRelease(9_000L))
    }

    @Test fun linkResetDiscardsTheOldHeadsetsMediaAndReleaseDeadline() {
        val link = AacpSessionPolicy.AudioLink()
        link.update(true, false, 0L)
        link.reset()
        assertFalse(link.canOpen)
        link.update(false, true, 100L)
        link.update(false, false, 200L)
        link.reset()
        assertFalse(link.hasAudio)
        assertFalse(link.shouldRelease(5_000L))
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
