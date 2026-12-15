package com.liu233.omtracker

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchMotionTest {
    @Test fun followsUpstreamVisualAndImuWeightsOnBothAxes() {
        for (sign in listOf(-1f, 1f)) {
            val axis = SearchMotion()
            axis.observe(200f, 0L)
            axis.observe(200f + 10f * sign, 50_000_000L)
            assertEquals(70f * sign, axis.velocity, .001f)
            assertEquals((3.5f * .45f - 2f * .55f) * sign,
                axis.predict(100_000_000L, -2f * sign), .001f)
            axis.observe(200f + 10f * sign, 100_000_000L)
            assertEquals(45.5f * sign, axis.velocity, .001f)
        }
    }

    @Test fun boundedPredictionDecaysOnLossAndClearsOnNewSelection() {
        val axis = SearchMotion()
        axis.observe(100f, 0L)
        axis.observe(120f, 20_000_000L)
        axis.miss()
        assertEquals(280f, axis.velocity, .001f)
        assertEquals(280f * .06f * .45f, axis.predict(180_000_000L, 0f), .001f)
        assertEquals(48f, axis.predict(180_000_000L, 100f), .001f)
        axis.observe(500f, 300_000_000L)
        assertEquals(0f, axis.velocity, 0f)
        axis.observe(450f, 320_000_000L)
        axis.reset()
        assertEquals(0f, axis.predict(340_000_000L, 0f), 0f)
    }
}
