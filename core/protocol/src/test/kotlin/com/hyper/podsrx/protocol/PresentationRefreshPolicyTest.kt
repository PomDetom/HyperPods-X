package com.hyper.podsrx.protocol

import com.hyper.podsrx.protocol.PresentationRefreshPolicy.Action
import com.hyper.podsrx.protocol.PresentationRefreshPolicy.Surface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PresentationRefreshPolicyTest {
    private fun r(level: Int?, precise: Boolean = false) = Reading(level, false, precise, 0L)

    @Test fun hasEarbudBatteryChecksLeftAndRightOnly() {
        assertFalse(PresentationRefreshPolicy.hasEarbudBattery(mapOf(8 to r(70))))
        assertTrue(PresentationRefreshPolicy.hasEarbudBattery(mapOf(4 to r(80))))
        assertTrue(PresentationRefreshPolicy.hasEarbudBattery(mapOf(2 to r(0))))
    }

    @Test fun notificationUpdatesOnMissingToValidAndCoarseToPrecise() {
        val policy = PresentationRefreshPolicy()
        policy.onShown(Surface.NOTIFICATION, emptyMap(), 1_000L)

        // Empty -> empty does not trigger an update.
        assertEquals(Action.NONE, policy.onReadings(emptyMap(), 1_500L))

        val coarse = mapOf(4 to r(80, precise = false), 2 to r(90, precise = false))
        assertEquals(Action.UPDATE_NOTIFICATION, policy.onReadings(coarse, 2_000L))

        // Unchanged coarse reading is a no-op.
        assertEquals(Action.NONE, policy.onReadings(coarse, 3_000L))

        // Precise AACP reading triggers a silent refresh.
        val precise = mapOf(4 to r(82, precise = true), 2 to r(90, precise = true), 8 to r(55, precise = true))
        assertEquals(Action.UPDATE_NOTIFICATION, policy.onReadings(precise, 4_000L))
        assertEquals(Action.NONE, policy.onReadings(precise, 4_500L))
    }

    @Test fun notificationStopsRefreshingAfterWindowOrClear() {
        val policy = PresentationRefreshPolicy()
        policy.onShown(Surface.NOTIFICATION, emptyMap(), 1_000L)
        assertEquals(
            Action.NONE,
            policy.onReadings(mapOf(4 to r(80)), 1_000L + PresentationRefreshPolicy.NOTIFICATION_WINDOW_MS + 1L),
        )

        policy.onShown(Surface.NOTIFICATION, emptyMap(), 2_000L)
        policy.onCleared()
        assertEquals(Action.NONE, policy.onReadings(mapOf(4 to r(80)), 2_500L))
    }

    @Test fun islandRefreshesOnceOnlyWhenShownWithoutEarbudBattery() {
        val policy = PresentationRefreshPolicy()
        policy.onShown(Surface.ISLAND, mapOf(8 to r(60)), 1_000L)

        // Case-only update does not reshow the island.
        assertEquals(Action.NONE, policy.onReadings(mapOf(8 to r(65)), 1_500L))

        // First earbud battery within window reshow once.
        val buds = mapOf(4 to r(80), 2 to r(80), 8 to r(65))
        assertEquals(Action.RESHOW_ISLAND, policy.onReadings(buds, 2_000L))

        // Subsequent refinement is ignored so the island does not bounce repeatedly.
        assertEquals(Action.NONE, policy.onReadings(mapOf(4 to r(83, precise = true)), 2_500L))
    }

    @Test fun islandWithInitialBatteryOrExpiredWindowDoesNotReshow() {
        val policy = PresentationRefreshPolicy()
        policy.onShown(Surface.ISLAND, mapOf(4 to r(80)), 1_000L)
        assertEquals(Action.NONE, policy.onReadings(mapOf(4 to r(82, precise = true)), 2_000L))

        policy.onShown(Surface.ISLAND, emptyMap(), 1_000L)
        assertEquals(
            Action.NONE,
            policy.onReadings(mapOf(4 to r(80)), 1_000L + PresentationRefreshPolicy.ISLAND_WINDOW_MS + 1L),
        )
    }
}
