package com.liu233.omtracker

import org.junit.Assert.*
import org.junit.Test

class VotStartGuardTest {
    private val guard = VotStartGuard().apply { select(.78f, .22f, .20f, .10f) }
    private fun sample(ms: Long, x: Float = .78f, y: Float = .22f, score: Float = 1f, axis: Int = 1) =
        guard.limit(ms * 1_000_000, x, y, score, axis)

    @Test fun rejectsSingleFrameAndWrongSubjectEvenAfterSeveralConsistentFrames() {
        assertEquals(0f, sample(0), 0f)
        repeat(8) { assertEquals(0f, sample(50L * (it + 1), .2f, .8f), 0f) }
        assertFalse(guard.active)
        assertEquals(0f, sample(450), 0f)
        assertEquals(.025f, sample(500), 0f)
    }

    @Test fun onlyRampsFromTheFirstConfirmedCommandAtDifferentFrameRates() {
        for (step in listOf(17L, 33L, 50L, 100L)) {
            guard.restart()
            var t = 0L
            while (t < 40) {
                assertEquals(0f, sample(t), 0f)
                t += step
            }
            assertEquals(.025f, sample(t), 0f)
            assertEquals(.037f, sample(t + 100), 1e-5f)
            assertEquals(.073f, sample(t + 200), 1e-5f)
            for (i in 3L..7L) sample(t + i * 100)
            assertEquals(.48f, sample(t + 800), 0f)
        }
    }

    @Test fun startupJumpStopsAndCannotRearmOnTheBackground() {
        sample(0)
        sample(50)
        assertTrue(guard.active)
        assertEquals(0f, sample(100, y = .45f), 0f)
        assertFalse(guard.active)
        assertEquals(0f, sample(150, y = .45f), 0f)
        assertEquals(0f, sample(200, y = .45f), 0f)
        assertEquals(0f, sample(250), 0f)
        assertEquals(.025f, sample(300), 0f)
    }

    @Test fun burstNeedsEstablishedLockAndIndependentAppearanceConfirmation() {
        fun burst(age: Int, confirmed: Boolean, distance: Float = .11f, score: Float = .83f): Float {
            guard.select(.78f, .22f, .20f, .10f)
            sample(0)
            sample(50)
            for (t in 100 until 50 + age step 50)
                guard.limit(t * 1_000_000L, .78f, .22f, .83f, 1, confirmed)
            return guard.limit((50 + age) * 1_000_000L, .78f - distance, .22f, score, 1, confirmed)
        }
        assertEquals(0f, burst(50, true), 0f)
        assertEquals(0f, burst(100, true), 0f)
        assertEquals(0f, burst(300, false), 0f)
        assertEquals(0f, burst(300, true, .18f), 0f)
        assertEquals(0f, burst(300, true, score = .43f), 0f)
        assertTrue(burst(150, true) > 0f)
        assertTrue(burst(300, true) > 0f)
    }

    @Test fun rechecksAfterDropoutStaleFrameAxisChangeAndReselection() {
        sample(0)
        sample(50)
        assertEquals(0f, sample(100, score = .2f), 0f)
        assertFalse(guard.active)
        sample(150)
        assertEquals(.025f, sample(200), 0f)
        assertEquals(0f, sample(360), 0f)
        assertEquals(.025f, sample(410), 0f)
        assertEquals(0f, sample(460, axis = 3), 0f)
        assertEquals(.025f, sample(510, axis = 3), 0f)
        guard.select(.3f, .4f, .2f, .3f)
        assertEquals(0f, sample(560), 0f)
        assertEquals(0f, sample(610, .3f, .4f), 0f)
        assertEquals(.025f, sample(660, .3f, .4f), 0f)
        assertEquals(0f, sample(710, x = Float.NaN), 0f)
    }
}
