package com.rtbishop.look4sat.feature.map

import com.rtbishop.look4sat.core.presentation.getDefaultPass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MapNextPassTest {
    // Ordinary Map reads the repository's raw pass list. The Passes screen
    // computes progress on copies, so even an expired history row can still be 0%.
    private val base = getDefaultPass()
    private val older = base.copy(aosTime = 8 * 3_600_000L, losTime = 8 * 3_600_000L + 600_000L)
    private val upcoming = base.copy(aosTime = 9 * 3_600_000L + 2_400_000L, losTime = 9 * 3_600_000L + 3_000_000L)

    @Test fun countdownUsesNextPassEvenWithAnExpiredHistoryRow() {
        val now = 9 * 3_600_000L + 1_800_000L
        val next = requireNotNull(nextMapPass(listOf(older, upcoming), now))
        assertEquals(0f, older.progress, 0f)
        assertEquals(upcoming, next)
        assertEquals(600_000L, next.aosTime - now)
    }

    @Test fun countdownSwitchesAtLosWithoutARepositoryRefresh() {
        val cached = listOf(older, upcoming)
        assertEquals(older, nextMapPass(cached, older.losTime - 1L))
        assertEquals(upcoming, nextMapPass(cached, older.losTime))
        assertNull(nextMapPass(cached, upcoming.losTime))
    }
}
