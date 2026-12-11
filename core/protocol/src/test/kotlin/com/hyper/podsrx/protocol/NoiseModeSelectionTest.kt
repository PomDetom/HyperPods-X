package com.hyper.podsrx.protocol

import com.hyper.podsrx.protocol.NoiseModeSelection.Update
import org.junit.Assert.assertEquals
import org.junit.Test

class NoiseModeSelectionTest {
    @Test fun keepsSelectionUntilConfirmationDuringReadback() {
        val selection = NoiseModeSelection(3)
        assertEquals(Update.WAIT, selection.observe(2, 0, readingBack = false))
        selection.accepted()
        assertEquals(Update.WAIT, selection.observe(2, 3, readingBack = true))
        assertEquals(Update.FINISH, selection.observe(3, 0, readingBack = true))
    }

    @Test fun resendsOnceIfReadbackInterruptedTheCommand() {
        val selection = NoiseModeSelection(3)
        selection.accepted()
        assertEquals(Update.WAIT, selection.observe(2, 0, readingBack = true))
        assertEquals(Update.RESEND, selection.observe(2, 0, readingBack = false))
        assertEquals(Update.WAIT, selection.observe(2, 0, readingBack = false))
        selection.accepted()
        assertEquals(Update.FINISH, selection.observe(2, 0, readingBack = false))
    }

    @Test fun settlesIfHostTimesOutOrOwnsADifferentRequest() {
        val selection = NoiseModeSelection(3)
        selection.accepted()
        assertEquals(Update.FINISH, selection.observe(2, 0, readingBack = false))
        assertEquals(Update.FINISH, selection.observe(2, 4, readingBack = false))
    }
}
