package com.ganga.gallery

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrashTest {
    private val now = 100 * DAY_MS

    @Test fun keptForTheChosenDays() {
        assertFalse(trashDue(now - 29 * DAY_MS, 30, now)) // 29 days in: stays
        assertTrue(trashDue(now - 30 * DAY_MS, 30, now)) // 30 days in: goes (the bug: 30 was never cleared)
        assertTrue(trashDue(now - 2 * DAY_MS, 1, now))
        assertFalse(trashDue(now - DAY_MS / 2, 1, now))
    }
}
