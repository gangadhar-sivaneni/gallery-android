package com.ganga.gallery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteadyTest {
    @Test fun wobbleMovesNothingButARealDragDoes() {
        var x = 100f
        for (f in listOf(101f, 99f, 102f, 98f, 100f)) x = steady(x, f, 4f)
        assertEquals(100f, x, 0f)
        x = steady(x, 150f, 4f); assertEquals(146f, x, 0f)
        x = steady(x, 148f, 4f); assertEquals(146f, x, 0f) // wobble at the new spot
        x = steady(x, 100f, 4f); assertEquals(104f, x, 0f)
    }

    @Test fun onlyBigVideosOnAndroidsSoftwareDecoder() {
        assertTrue(slowDecoder("c2.android.avc.decoder", 3840, 2160))
        assertFalse(slowDecoder("c2.android.avc.decoder", 1920, 1080))
        assertFalse(slowDecoder("c2.mtk.avc.decoder", 3840, 2160))
    }
}
