package com.hyper.podsrx.protocol

import com.hyper.podsrx.protocol.ControlCommands.Admission
import com.hyper.podsrx.protocol.ControlCommands.Command
import com.hyper.podsrx.protocol.ControlCommands.Rejection
import com.hyper.podsrx.protocol.ControlCommands.Send
import kotlin.test.*

class ControlCommandsTest {
    private val log = mutableListOf<String>()
    // Stands in for the app's Controls.allowed: a strength range and a four-way mode choice.
    private val commands = ControlCommands({ id, values -> values.first() in (if (id == 0x2e) 0..100 else 1..4) }, object : ControlCommands.Effects {
        override fun accepted(command: Command) { log += "accepted ${command.id}" }
        override fun completed(command: Command) { log += "completed ${command.id}" }
        override fun adaptiveSent() { log += "adaptiveSent" }
        override fun adaptiveRevoked() { log += "adaptiveRevoked" }
    })

    private val adaptive = mapOf(0x0d to listOf(4), 0x2e to listOf(50))
    private fun view(
        controls: Map<Int, List<Int>> = adaptive, pending: Set<Int> = emptySet(),
        connected: Boolean = true, readingBack: Boolean = false, equalizer: List<Int>? = listOf(1, 50, 50, 50)
    ) = ControlCommands.View(connected, readingBack, controls, pending, equalizer)

    private fun accept(id: Int, values: List<Int>, view: ControlCommands.View = view()): Command =
        (commands.enqueue(id, values, view) as Admission.Accepted).command

    @Test fun admissionNeedsAConnectedSettledChannel() {
        assertEquals(Admission.Rejected(Rejection.NOT_CONNECTED), commands.enqueue(0x0d, listOf(2), view(connected = false)))
        assertEquals(Admission.Rejected(Rejection.READING_BACK), commands.enqueue(0x0d, listOf(2), view(readingBack = true)))
        assertTrue(log.isEmpty())
    }

    @Test fun strengthNeedsAdaptiveModeAndAReportedStrength() {
        val noStrength = mapOf(0x0d to listOf(4))
        assertEquals(Admission.Rejected(Rejection.ADAPTIVE_NOT_READY), commands.enqueue(0x2e, listOf(30), view(noStrength)))
        assertEquals(Admission.Rejected(Rejection.ADAPTIVE_NOT_READY),
            commands.enqueue(0x2e, listOf(30), view(mapOf(0x0d to listOf(2), 0x2e to listOf(50)))))
        assertEquals(Admission.Rejected(Rejection.ADAPTIVE_NOT_READY), commands.enqueue(0x2e, listOf(30), view(pending = setOf(0x0d))))
    }

    @Test fun modeWaitsForAStrengthInFlight() {
        assertEquals(Admission.Rejected(Rejection.MODE_WHILE_ADAPTIVE), commands.enqueue(0x0d, listOf(2), view(pending = setOf(0x2e))))
    }

    @Test fun valuesAreJudgedPerControl() {
        // The injected rule and a reported control are both required.
        assertEquals(Admission.Rejected(Rejection.NOT_ALLOWED), commands.enqueue(0x0d, listOf(9), view()))
        assertEquals(Admission.Rejected(Rejection.NOT_ALLOWED), commands.enqueue(0x1b, listOf(1), view()))
        // Equalizer: state 1..2, bands 0..100, and only after the headset reported one.
        assertIs<Admission.Accepted>(commands.enqueue(256, listOf(2, 0, 100, 50), view()))
        assertEquals(Admission.Rejected(Rejection.NOT_ALLOWED), commands.enqueue(256, listOf(3, 0, 0, 0), view()))
        assertEquals(Admission.Rejected(Rejection.NOT_ALLOWED), commands.enqueue(256, listOf(1, 0, 0, 0), view(equalizer = null)))
        // Call control: four bytes, second one 2 or 3, on a headset that reports it that way.
        val call = adaptive + (0x24 to listOf(0, 3, 0, 0))
        assertIs<Admission.Accepted>(commands.enqueue(0x24, listOf(0, 2, 0, 0), view(call)))
        assertEquals(Admission.Rejected(Rejection.NOT_ALLOWED), commands.enqueue(0x24, listOf(0, 4, 0, 0), view(call)))
    }

    @Test fun aSecondWishWaitsForTheFirst() {
        val first = accept(0x0d, listOf(2))
        assertEquals(Admission.Unchanged, commands.enqueue(0x0d, listOf(3), view()))
        assertEquals(2, commands.desiredValue(0x0d))
        assertTrue(commands.isCurrent(first))
    }

    @Test fun strengthReplacesTheTargetButSkipsNoOps() {
        // Already reported, nothing in flight.
        assertEquals(Admission.Unchanged, commands.enqueue(0x2e, listOf(50), view()))
        val first = accept(0x2e, listOf(30))
        assertEquals(Admission.Unchanged, commands.enqueue(0x2e, listOf(30), view()))
        val second = accept(0x2e, listOf(70))
        assertFalse(commands.isCurrent(first))
        assertTrue(commands.isCurrent(second))
        assertEquals(Send.STALE, commands.beforeSend(first, adaptive))
    }

    @Test fun strengthOutsideAdaptiveModeIsSettledUnsent() {
        val command = accept(0x2e, listOf(30))
        assertEquals(Send.NOT_ADAPTIVE, commands.beforeSend(command, mapOf(0x0d to listOf(2))))
        assertNull(commands.desiredValue(0x2e))
        assertEquals(listOf("accepted 46", "completed 46"), log)
    }

    @Test fun strengthIsNotAwaitedOtherWritesAre() {
        val strength = accept(0x2e, listOf(30))
        assertEquals(Send.SEND, commands.beforeSend(strength, adaptive))
        assertFalse(commands.sent(strength))
        assertTrue("adaptiveSent" in log)
        // The target stays wanted until the mode changes or a newer value replaces it.
        assertTrue(commands.isCurrent(strength))
        val mode = accept(0x0d, listOf(2))
        assertTrue(commands.sent(mode))
    }

    @Test fun matchingReportCompletesByPrefix() {
        val command = accept(0x0d, listOf(3))
        val other = commands.onControl(0x0d, listOf(2, 0, 0, 0))
        assertFalse(other.matched)
        assertTrue(commands.isCurrent(command))
        val report = commands.onControl(0x0d, listOf(3, 0, 0, 0))
        assertEquals(command, report.expected)
        assertTrue(report.matched)
        assertFalse(commands.isCurrent(command))
        // The timeout finds nothing left to settle.
        assertFalse(commands.complete(command))
    }

    @Test fun leavingAdaptiveRevokesTheStrength() {
        val strength = accept(0x2e, listOf(30))
        commands.onControl(0x0d, listOf(2))
        assertFalse(commands.isCurrent(strength))
        assertTrue("adaptiveRevoked" in log)
        log.clear()
        commands.onControl(0x0d, listOf(4))
        assertTrue(log.isEmpty())
    }

    @Test fun leavingAdaptiveKeepsAlreadySentStrengthTarget() {
        val strength = accept(0x2e, listOf(30))
        assertFalse(commands.sent(strength))
        log.clear()
        commands.onControl(0x0d, listOf(2))
        assertTrue(commands.isCurrent(strength))
        assertEquals(30, commands.desiredValue(0x2e))
        assertFalse("adaptiveRevoked" in log)

        commands.onControl(0x0d, listOf(4))
        assertIs<Admission.Accepted>(commands.enqueue(0x2e, listOf(50), view()))
        assertEquals(50, commands.desiredValue(0x2e))

        commands.disconnected {}
        assertNull(commands.desiredValue(0x2e))
    }

    @Test fun equalizerCompletesOnAnExactReport() {
        val command = accept(256, listOf(2, 10, 20, 30))
        val nonMatching = commands.onEqualizer(listOf(2, 10, 20, 31))
        assertEquals(command, nonMatching.expected)
        assertFalse(nonMatching.matched)
        assertTrue(commands.isCurrent(command))
        val matching = commands.onEqualizer(listOf(2, 10, 20, 30))
        assertEquals(command, matching.expected)
        assertTrue(matching.matched)
        assertFalse(commands.isCurrent(command))
    }

    @Test fun onlyOneReadbackRunsAndOnlyForTheCurrentWrite() {
        val mode = accept(0x0d, listOf(2))
        val strength = accept(0x2e, listOf(30))
        assertFalse(commands.claimReadback(strength))
        assertTrue(commands.claimReadback(mode))
        assertFalse(commands.claimReadback(mode))
        commands.releaseReadback()
        assertTrue(commands.claimReadback(mode))
        commands.releaseReadback()
        commands.complete(mode)
        assertFalse(commands.claimReadback(mode))
    }

    @Test fun settingReadbackCannotReopenAfterMediaMovedAway() {
        val link = AacpSessionPolicy.AudioLink()
        link.update(true, false, 0L)
        val mode = accept(ControlCommands.MODE, listOf(2))
        assertTrue(commands.sent(mode))
        link.update(false, false, 50L)
        assertFalse(commands.prepareReadback(session = 7) { link.canOpen })
        commands.disconnected { assertFalse(it) }
        assertFalse(commands.isCurrent(mode))
        link.update(true, false, 5_000L)
        assertFalse(commands.opened())
    }

    @Test fun readbackSessionsAreTrackedAcrossReconnects() {
        assertFalse(commands.opened())
        commands.prepareReadback(session = 7)
        assertTrue(commands.opened())
        assertFalse(commands.opened())
        assertFalse(commands.endsReadback(0x0d, 7))
        assertTrue(commands.endsReadback(0x0d, 8))
        assertFalse(commands.endsReadback(0x0a, 8))
    }

    @Test fun disconnectKeepsWishesOnlyForAReadback() {
        val mode = accept(0x0d, listOf(2))
        val strength = accept(0x2e, listOf(30))
        commands.prepareReadback(session = 1)
        var preserved: Boolean? = null
        commands.disconnected { preserved = it }
        assertEquals(true, preserved)
        assertTrue(commands.isCurrent(mode))
        assertFalse(commands.isCurrent(strength))
        commands.opened()
        commands.disconnected { preserved = it }
        assertEquals(false, preserved)
        assertFalse(commands.isCurrent(mode))
    }

    @Test fun atomicPrepareReadbackArmsOnlyWhenUpdateAccepts() {
        val mode = accept(0x0d, listOf(2))
        assertFalse(commands.prepareReadback(session = 3) { false })
        var preserved: Boolean? = null
        commands.disconnected { preserved = it }
        assertEquals(false, preserved)
        assertFalse(commands.opened())
        assertFalse(commands.isCurrent(mode))

        val retry = accept(0x0d, listOf(3))
        assertTrue(commands.prepareReadback(session = 4) { true })
        commands.disconnected { preserved = it }
        assertEquals(true, preserved)
        assertTrue(commands.isCurrent(retry))
        assertTrue(commands.opened())
    }

    @Test fun offModeRequires0x34AllowingIt() {
        val offDisallowed = mapOf(0x0d to listOf(2), 0x34 to listOf(2))
        assertFalse(ControlCommands.isOffModeAllowed(offDisallowed))
        assertEquals(Admission.Rejected(Rejection.NOT_ALLOWED), commands.enqueue(0x0d, listOf(1), view(offDisallowed)))
        assertIs<Admission.Accepted>(commands.enqueue(0x0d, listOf(3), view(offDisallowed)))

        val offAllowed = mapOf(0x0d to listOf(2), 0x34 to listOf(1))
        assertTrue(ControlCommands.isOffModeAllowed(offAllowed))
        assertTrue(ControlCommands.isOffModeAllowed(mapOf(0x0d to listOf(2))))
        val commands2 = ControlCommands({ _, values -> values.first() in 1..4 }, object : ControlCommands.Effects {
            override fun accepted(command: Command) {}
            override fun completed(command: Command) {}
            override fun adaptiveSent() {}
            override fun adaptiveRevoked() {}
        })
        assertIs<Admission.Accepted>(commands2.enqueue(0x0d, listOf(1), view(offAllowed)))
    }

    @Test fun sharedControlValidationCoversAllFourteenSettings() {
        val toggleIds = listOf(0x1b, 0x28, 0x26, 0x34, 0x0a, 0x25, 0x35)
        for (id in toggleIds) {
            assertTrue(ControlCommands.isControlAllowed(id, listOf(1, 0, 0, 0)), "id=$id val=1")
            assertTrue(ControlCommands.isControlAllowed(id, listOf(2, 9, 0, 0)), "id=$id val=2")
            assertFalse(ControlCommands.isControlAllowed(id, listOf(0, 0, 0, 0)), "id=$id val=0")
            assertFalse(ControlCommands.isControlAllowed(id, listOf(3, 0, 0, 0)), "id=$id val=3")
        }
        val threeWayIds = listOf(0x01, 0x17, 0x18, 0x23)
        for (id in threeWayIds) {
            for (v in 0..2) assertTrue(ControlCommands.isControlAllowed(id, listOf(v)), "id=$id val=$v")
            assertFalse(ControlCommands.isControlAllowed(id, listOf(3)), "id=$id val=3")
        }
        assertTrue(ControlCommands.isControlAllowed(0x0d, listOf(1)))
        assertTrue(ControlCommands.isControlAllowed(0x0d, listOf(4)))
        assertFalse(ControlCommands.isControlAllowed(0x0d, listOf(5)))
        assertTrue(ControlCommands.isControlAllowed(0x2e, listOf(0)))
        assertTrue(ControlCommands.isControlAllowed(0x2e, listOf(100)))
        assertFalse(ControlCommands.isControlAllowed(0x2e, listOf(101)))
        assertFalse(ControlCommands.isControlAllowed(0x1f, listOf(14)))
        assertTrue(ControlCommands.isControlAllowed(0x1f, listOf(15)))
        assertTrue(ControlCommands.isControlAllowed(0x1f, listOf(100)))
        assertFalse(ControlCommands.isControlAllowed(0x1f, listOf(101)))
        assertFalse(ControlCommands.isControlAllowed(0x99, listOf(1)))
        assertFalse(ControlCommands.isControlAllowed(0x0d, emptyList()))
        assertFalse(ControlCommands.isControlAllowed(0x0d, listOf(1, 2, 3, 4, 5)))
        assertFalse(ControlCommands.isControlAllowed(0x0d, listOf(1, 256)))
    }

    @Test fun writeHelpersPreserveUneditedBytes() {
        assertEquals(listOf(42), ControlCommands.valuesForWrite(0x2e, 42, listOf(50, 1, 2, 3)))
        assertEquals(listOf(60, 80, 7, 9), ControlCommands.valuesForWrite(0x1f, 60, listOf(80, 80, 7, 9)))

        assertEquals(listOf(9, 2, 7, 11), ControlCommands.callControlValues(true, listOf(9, 3, 7, 11)))
        assertEquals(listOf(9, 3, 7, 11), ControlCommands.callControlValues(false, listOf(9, 2, 7, 11)))
        assertNull(ControlCommands.callControlValues(true, listOf(9, 3, 7)))
        assertNull(ControlCommands.callControlValues(true, listOf(9, 3, 7, 256)))
    }
}
