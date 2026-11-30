/* SPDX-License-Identifier: GPL-3.0-or-later
 * HyperPods-X: bounded refresh policy for active lid and connection presentations.
 */
package com.hyper.podsrx.protocol

/**
 * Tracks an active notification or Super Island presentation so late or refined battery readings
 * (such as the first decoded advertisement frame or AACP 0x04 readback) update it once without
 * re-posting dismissed notifications or looping island animations.
 */
class PresentationRefreshPolicy {
    enum class Surface {
        NONE,
        NOTIFICATION,
        ISLAND,
    }

    enum class Action {
        NONE,
        UPDATE_NOTIFICATION,
        RESHOW_ISLAND,
    }

    private var surface = Surface.NONE
    private var shownAtMs = Long.MIN_VALUE / 2
    private var shownLevels: Map<Int, Pair<Int?, Boolean>> = emptyMap()
    private var islandNeedsBattery = false

    fun onShown(surface: Surface, readings: Map<Int, Reading>, nowMs: Long) {
        if (surface == Surface.NONE) {
            onCleared()
            return
        }
        this.surface = surface
        this.shownAtMs = nowMs
        this.shownLevels = snapshotOf(readings)
        this.islandNeedsBattery = surface == Surface.ISLAND && !hasEarbudBattery(readings)
    }

    fun onCleared() {
        surface = Surface.NONE
        shownAtMs = Long.MIN_VALUE / 2
        shownLevels = emptyMap()
        islandNeedsBattery = false
    }

    fun onReadings(readings: Map<Int, Reading>, nowMs: Long): Action {
        return when (surface) {
            Surface.NONE -> Action.NONE
            Surface.NOTIFICATION -> {
                if (nowMs - shownAtMs !in 0..NOTIFICATION_WINDOW_MS) {
                    onCleared()
                    return Action.NONE
                }
                val next = snapshotOf(readings)
                if (next == shownLevels || COMPONENTS.none { next[it]?.first in 0..100 }) {
                    return Action.NONE
                }
                shownLevels = next
                Action.UPDATE_NOTIFICATION
            }
            Surface.ISLAND -> {
                if (nowMs - shownAtMs !in 0..ISLAND_WINDOW_MS) {
                    onCleared()
                    return Action.NONE
                }
                if (!islandNeedsBattery || !hasEarbudBattery(readings)) {
                    return Action.NONE
                }
                islandNeedsBattery = false
                shownLevels = snapshotOf(readings)
                shownAtMs = nowMs
                Action.RESHOW_ISLAND
            }
        }
    }

    companion object {
        const val NOTIFICATION_WINDOW_MS = 60_000L
        const val ISLAND_WINDOW_MS = 5_000L
        private val COMPONENTS = listOf(4, 2, 8)

        @JvmStatic
        fun hasEarbudBattery(readings: Map<Int, Reading>): Boolean =
            readings[4]?.level in 0..100 || readings[2]?.level in 0..100

        private fun snapshotOf(readings: Map<Int, Reading>): Map<Int, Pair<Int?, Boolean>> =
            COMPONENTS.associateWith { component ->
                val reading = readings[component]
                val validLevel = reading?.level?.takeIf { it in 0..100 }
                validLevel to (validLevel != null && reading.precise)
            }
    }
}
