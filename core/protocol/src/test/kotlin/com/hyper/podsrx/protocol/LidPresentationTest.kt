package com.hyper.podsrx.protocol

import com.hyper.podsrx.protocol.LidPresentation.*
import kotlin.test.Test
import kotlin.test.assertEquals

class LidPresentationTest {
    @Test fun unlockedOpenUsesTheForeground() {
        assertEquals(NATIVE_DIALOG, LidPresentation.select(true, true, false, true))
        assertEquals(NATIVE_ISLAND, LidPresentation.select(true, true, false, false))
    }

    @Test fun unavailableScreenUsesNotificationsOnlyWhenTheLidPopupIsEnabled() {
        assertEquals(NOTIFICATION, LidPresentation.select(true, true, true, true))
        assertEquals(NOTIFICATION, LidPresentation.select(true, false, false, false))
        assertEquals(SILENT, LidPresentation.select(false, true, true, true))
        assertEquals(SILENT, LidPresentation.select(false, true, false, true))
    }
}
