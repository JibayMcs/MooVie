package fr.moovie.tv.data.watch

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProgressSaveRuleTest {

    @Test
    fun firstWriteGoesThrough() {
        assertTrue(shouldSaveProgress(60_000, null, null, 1_000))
    }

    @Test
    fun nothingAtPositionZero() {
        assertFalse(shouldSaveProgress(0, null, null, 1_000, urgent = true))
    }

    @Test
    fun cadenceIsThirtySeconds() {
        assertFalse(shouldSaveProgress(100_000, 60_000, 0, 29_000))
        assertTrue(shouldSaveProgress(100_000, 60_000, 0, 30_000))
    }

    @Test
    fun smallMoveIsNeverWritten() {
        assertFalse(shouldSaveProgress(65_000, 60_000, 0, 120_000))
        assertFalse(shouldSaveProgress(55_000, 60_000, 0, 120_000, urgent = true))
    }

    @Test
    fun urgentSkipsCadenceButNotMovement() {
        assertTrue(shouldSaveProgress(70_000, 60_000, 0, 5_000, urgent = true))
        assertFalse(shouldSaveProgress(69_999, 60_000, 0, 5_000, urgent = true))
    }

    @Test
    fun backwardSeekCounts() {
        assertTrue(shouldSaveProgress(10_000, 60_000, 0, 5_000, urgent = true))
    }
}
