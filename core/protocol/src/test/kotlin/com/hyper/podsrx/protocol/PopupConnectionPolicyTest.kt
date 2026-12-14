package com.hyper.podsrx.protocol

import com.hyper.podsrx.protocol.PopupConnectionPolicy.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PopupConnectionPolicyTest {
    private val policy = PopupConnectionPolicy()

    @Test fun onlyProfileConfirmationCompletesRequest() {
        assertTrue(policy.begin(0))
        assertFalse(policy.begin(1))
        policy.onProfile(false, true, 100)
        assertEquals(State.CONNECTING, policy.state)
        policy.onProfile(true, false, 200)
        assertFalse(policy.begin(300))
        policy.expire(16_000)
        assertEquals(State.CONNECTED, policy.state)
        policy.onProfile(false, false, 17_000)
        assertEquals(State.READY, policy.state)
    }

    @Test fun existingSystemConnectionIsNotDuplicatedOrExtended() {
        policy.onProfile(false, true, 500)
        assertFalse(policy.begin(600))
        policy.onProfile(false, true, 10_000)
        policy.expire(15_499)
        assertEquals(State.CONNECTING, policy.state)
        policy.expire(15_500)
        assertEquals(State.FAILED, policy.state)
        assertTrue(policy.begin(16_000))
        policy.expire(16_001)
        assertEquals(State.CONNECTING, policy.state)
    }

    @Test fun failureAllowsRetryAndLateSuccessIsAuthoritative() {
        policy.onProfile(false, false, 0)
        assertTrue(policy.begin(10))
        policy.onProfile(false, false, 20)
        assertEquals(State.FAILED, policy.state)
        assertTrue(policy.begin(30))
        policy.expire(15_030)
        assertEquals(State.FAILED, policy.state)
        policy.onProfile(true, false, 15_100)
        assertEquals(State.CONNECTED, policy.state)
    }
}
