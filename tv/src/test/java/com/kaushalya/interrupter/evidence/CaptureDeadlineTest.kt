package com.kaushalya.interrupter.evidence

import org.junit.Assert.*
import org.junit.Test

class CaptureDeadlineTest {
    private var now = 0L

    @Test
    fun wrongScreenExpiresWithoutDialogRecovery() {
        val deadline = CaptureDeadline({ now })
        now = 14_999
        assertFalse(deadline.expired())
        now = 15_000
        assertTrue(deadline.expired())
        assertEquals(0, deadline.recoveries)
    }

    @Test
    fun dialogDismissedAfterDeadlineGivesAnotherFullCaptureWindow() {
        val deadline = CaptureDeadline({ now })
        now = 16_000
        assertTrue(deadline.expired())
        deadline.recover { timeout ->
            assertEquals(45_000L, timeout)
            now += 20_000
        }
        assertFalse(deadline.expired())
        now += 14_999
        assertFalse(deadline.expired())
        now += 1
        assertTrue(deadline.expired())
    }

    @Test
    fun repeatedDialogsStopAtRecoveryLimit() {
        val deadline = CaptureDeadline({ now })
        repeat(5) { deadline.recover { now += 1_000 } }
        val error = assertThrows(AssertionError::class.java) {
            deadline.recover { fail("recovery limit exceeded") }
        }
        assertTrue(error.message!!.contains("ANR dialogs kept interrupting"))
    }

    @Test
    fun recoveryCannotExceedOverallLimit() {
        val deadline = CaptureDeadline({ now })
        now = 100_000
        deadline.recover { timeout ->
            assertEquals(20_000L, timeout)
            now += 10_000
        }
        assertFalse(deadline.expired())
        now = 120_000
        assertTrue(deadline.expired())
        assertThrows(AssertionError::class.java) { deadline.recover {} }
    }

    @Test
    fun failedReadinessDoesNotGrantAnotherWindow() {
        val deadline = CaptureDeadline({ now })
        now = 15_000
        assertThrows(AssertionError::class.java) {
            deadline.recover { throw AssertionError("System UI did not become ready") }
        }
        assertTrue(deadline.expired())
    }
}
