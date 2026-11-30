package com.bolkar.copilot.model

import org.junit.Assert.*
import org.junit.Test

class ConfirmationGateTest {
    private var time = 1_000L
    private val gate = ConfirmationGate<String>({ time })
    @Test fun approvalExecutesOnlyOnce() {
        gate.propose("send", "screen-a")
        assertEquals("send", gate.consume("screen-a"))
        assertNull(gate.consume("screen-a"))
    }
    @Test fun cancelledApprovalCannotExecute() {
        gate.propose("pay", "screen-a")
        gate.cancel()
        assertNull(gate.consume("screen-a"))
    }
    @Test fun screenChangeInvalidatesApproval() {
        gate.propose("submit", "screen-a")
        assertNull(gate.consume("screen-b"))
        assertNull(gate.consume("screen-a"))
    }
    @Test fun expiredApprovalCannotExecute() {
        gate.propose("delete", "screen-a")
        time += 90_000
        assertNull(gate.consume("screen-a"))
    }
    @Test fun changingDetailsReplacesPriorApproval() {
        gate.propose("old message", "screen-a")
        gate.propose("corrected message", "screen-a")
        assertEquals("corrected message", gate.consume("screen-a"))
    }
    @Test fun unknownScreenCannotBeConfirmed() {
        gate.propose("send", "")
        assertNull(gate.consume(""))
    }
    @Test fun confirmationWithoutReviewDoesNothing() {
        assertNull(gate.consume("screen-a"))
    }
}
