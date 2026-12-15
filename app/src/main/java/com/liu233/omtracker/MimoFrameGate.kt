package com.liu233.omtracker

import kotlin.math.abs

/** A pending callback is normal. A prolonged gap, an explicit loss or an expired box must stop motion. */
internal class MimoFrameGate {
    enum class State { PENDING, TRACKED, LOST, FAILED }
    private var lastSourceNs = 0L
    private var lastReplyNs = 0L
    private var awaitingFirst = false
    private var recovering = false
    private var candidateNs: Long? = null
    private var candidateX = 0f
    private var candidateY = 0f

    fun reset(nowNs: Long) {
        lastSourceNs = nowNs
        lastReplyNs = nowNs
        awaitingFirst = true
        recovering = false
        candidateNs = null
    }

    private fun lost(): State {
        recovering = true
        candidateNs = null
        return State.LOST
    }

    fun accept(status: Int, out: FloatArray, nowNs: Long): State {
        if (status == 0) return when {
            nowNs - lastReplyNs > 2_000_000_000L -> State.FAILED
            // There is no previous motion to stop while the first model callback warms up.
            awaitingFirst -> State.PENDING
            nowNs - (candidateNs ?: lastSourceNs) > 100_000_000L -> lost()
            else -> State.PENDING
        }
        lastReplyNs = nowNs
        awaitingFirst = false
        if (status == -1) return lost()
        if (status != 1 && status != 2) return State.FAILED
        if (out[0] !in 0f..1f || out[1] !in 0f..1f || out[2] !in 0.002f..1f ||
            out[3] !in 0.002f..1f || out[4] !in 0f..100f) return lost()
        // Both paths require a recent model anchor. Optical matching also verifies
        // the current pixels, so its own observation is newer than that anchor.
        lastSourceNs = if (status == 2) nowNs else nowNs - (out[4] * 1e6f).toLong()
        if (recovering) {
            // One isolated result between losses must not pulse the motor.
            val previous = candidateNs
            if (previous == null || nowNs - previous !in 1L..100_000_000L ||
                abs(candidateX - out[0]) > maxOf(.06f, out[2] * .75f) ||
                abs(candidateY - out[1]) > maxOf(.06f, out[3] * .75f)) {
                candidateNs = nowNs
                candidateX = out[0]
                candidateY = out[1]
                return State.PENDING
            }
            recovering = false
            candidateNs = null
        }
        return State.TRACKED
    }
}
