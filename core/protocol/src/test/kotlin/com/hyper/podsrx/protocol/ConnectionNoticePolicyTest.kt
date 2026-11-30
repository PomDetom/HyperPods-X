package com.hyper.podsrx.protocol

import com.hyper.podsrx.protocol.ConnectionNoticePolicy.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionNoticePolicyTest {
    private val rightEarbud = Battery(component = 2, level = 85, charging = false, connected = true)
    private val leftEarbud = Battery(component = 4, level = 90, charging = false, connected = true)
    private val caseBattery = Battery(component = 8, level = 70, charging = false, connected = true)
    private val disconnectedEarbud = Battery(component = 2, level = 85, charging = false, connected = false)

    @Test fun showsOnceAfterBatteriesThenA2dp() {
        val policy = ConnectionNoticePolicy()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = false)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.WAITING_PREREQUISITES, policy.evaluate(enabled = true, nowMs = 20_000L))

        policy.onAudioChanged(true)
        assertTrue(policy.shouldShow(enabled = true, nowMs = 20_500L))
        assertEquals(Decision.ALREADY_SHOWN, policy.evaluate(enabled = true, nowMs = 40_000L))
    }

    @Test fun showsOnValidEarbudBatteryWhenA2dpAlreadyConnected() {
        val policy = ConnectionNoticePolicy()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        assertFalse(policy.shouldShow(enabled = true, nowMs = 20_000L))

        policy.onBatteries(listOf(leftEarbud))
        assertTrue(policy.shouldShow(enabled = true, nowMs = 20_100L))
    }

    @Test fun caseOnlyOrDisconnectedEarbudDoesNotMarkBatteriesReady() {
        val policy = ConnectionNoticePolicy()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(caseBattery, disconnectedEarbud))
        assertEquals(Decision.WAITING_PREREQUISITES, policy.evaluate(enabled = true, nowMs = 20_000L))

        policy.onBatteries(listOf(rightEarbud))
        assertTrue(policy.shouldShow(enabled = true, nowMs = 20_100L))
    }

    @Test fun readbackReconnectStaysSilent() {
        val policy = ConnectionNoticePolicy()
        policy.onSessionOpened(wasReadback = true, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.ALREADY_SHOWN, policy.evaluate(enabled = true, nowMs = 20_000L))
    }

    @Test fun lidOpenSuppressesWithinCooldownAndAllowsNewSessionWithoutCloseEvent() {
        val policy = ConnectionNoticePolicy()
        policy.onLidOpened(nowMs = 10_000L)
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.COOLDOWN, policy.evaluate(enabled = true, nowMs = 15_000L))

        // Session's one-shot opportunity was consumed; even after cooldown it does not replay in the same session.
        assertEquals(Decision.ALREADY_SHOWN, policy.evaluate(enabled = true, nowMs = 25_000L))

        // A new session after the cooldown can show again even if no lid-close event was observed.
        policy.onSessionDisconnected()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.SHOW, policy.evaluate(enabled = true, nowMs = 25_000L))
    }

    @Test fun disabledSettingSuppressesConnectionNotice() {
        val policy = ConnectionNoticePolicy()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.DISABLED, policy.evaluate(enabled = false, nowMs = 20_000L))
    }

    @Test fun cooldownAppliesAcrossReconnects() {
        val policy = ConnectionNoticePolicy()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertTrue(policy.shouldShow(enabled = true, nowMs = 30_000L))

        policy.onSessionDisconnected()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.COOLDOWN, policy.evaluate(enabled = true, nowMs = 35_000L))

        policy.onSessionDisconnected()
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.SHOW, policy.evaluate(enabled = true, nowMs = 40_000L))
    }

    @Test fun resetClearsStateIncludingCooldown() {
        val policy = ConnectionNoticePolicy()
        policy.onLidOpened(nowMs = 50_000L)
        policy.reset()

        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertTrue(policy.shouldShow(enabled = true, nowMs = 51_000L))
    }

    @Test fun batteryLessLidOpenDoesNotSuppressConnectionNotice() {
        val policy = ConnectionNoticePolicy()
        policy.onLidOpened(nowMs = 10_000L, hasBattery = false)
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.SHOW, policy.evaluate(enabled = true, nowMs = 12_000L))
    }

    @Test fun refreshedIslandArmsCooldownAgainstDuplicateConnectionNotice() {
        val policy = ConnectionNoticePolicy()
        policy.onLidOpened(nowMs = 10_000L, hasBattery = false)
        policy.onIslandRefreshed(nowMs = 11_000L)
        policy.onSessionOpened(wasReadback = false, a2dpConnected = true)
        policy.onBatteries(listOf(rightEarbud))
        assertEquals(Decision.COOLDOWN, policy.evaluate(enabled = true, nowMs = 15_000L))
    }
}
