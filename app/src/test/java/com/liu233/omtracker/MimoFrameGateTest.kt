package com.liu233.omtracker

import com.liu233.omtracker.MimoFrameGate.State
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class MimoFrameGateTest {
    private val gate = MimoFrameGate()
    private val box = floatArrayOf(.5f, .4f, .2f, .2f, 35f, 2f)

    @Test fun warmupNeverPublishesBoxesOrExtendsTheRuntimeTimeout() {
        gate.reset(0)
        assertEquals(State.PENDING, gate.accept(0, box, 160_000_000))
        assertEquals(State.FAILED, gate.accept(0, box, 2_000_000_001))
        gate.reset(3_000_000_000)
        assertEquals(State.PENDING, gate.accept(0, box, 3_150_000_000))
        assertEquals(State.TRACKED, gate.accept(2, box, 3_170_000_000))
        assertEquals(State.LOST, gate.accept(0, box, 3_280_000_000))
        gate.reset(4_000_000_000)
        assertEquals(State.LOST, gate.accept(-1, box, 4_010_000_000))
        assertEquals(State.PENDING, gate.accept(2, box, 4_040_000_000))
    }

    @Test fun pendingDoesNotRenewSourceDeadline() {
        assertEquals(State.TRACKED, gate.accept(1, box, 50_000_000))
        assertEquals(State.PENDING, gate.accept(0, box, 115_000_000))
        assertEquals(State.LOST, gate.accept(0, box, 115_000_001))
        assertEquals(State.FAILED, gate.accept(0, box, 2_100_000_000))
    }

    @Test fun explicitLossStopsImmediatelyAndTwoConsistentFramesReacquire() {
        assertEquals(State.TRACKED, gate.accept(2, box, 100_000_000))
        assertEquals(State.LOST, gate.accept(-1, box, 101_000_000))
        assertEquals(State.PENDING, gate.accept(1, box, 144_000_000))
        assertEquals(State.TRACKED, gate.accept(2, box, 160_000_000))
        assertEquals(State.FAILED, gate.accept(-2, box, 161_000_000))
    }

    @Test fun intermittentLockNeverRestartsMotionAndReselectionClearsRecovery() {
        repeat(40) { n ->
            val t = n * 100_000_000L
            assertEquals(State.LOST, gate.accept(-1, box, t))
            assertEquals(State.PENDING, gate.accept(1, box, t + 50_000_000L))
        }
        gate.reset(5_000_000_000)
        assertEquals(State.TRACKED, gate.accept(1, box, 5_010_000_000))
    }

    @Test fun inconsistentOrDelayedCandidatesDoNotReacquire() {
        val far = box.copyOf().apply { this[0] = .9f }
        gate.accept(-1, box, 0)
        assertEquals(State.PENDING, gate.accept(1, box, 10_000_000))
        assertEquals(State.PENDING, gate.accept(1, far, 40_000_000))
        assertEquals(State.PENDING, gate.accept(1, far, 200_000_000))
        assertEquals(State.TRACKED, gate.accept(1, far, 220_000_000))
    }

    @Test fun verifiedMotionKeepsItsOwnClockWhenModelIsSlower() {
        box[4] = 90f
        assertEquals(State.TRACKED, gate.accept(2, box, 100_000_000))
        assertEquals(State.PENDING, gate.accept(0, box, 133_000_000))
        assertEquals(State.LOST, gate.accept(0, box, 201_000_000))
        box[4] = 101f
        assertEquals(State.LOST, gate.accept(2, box, 202_000_000))
    }

    @Test fun rejectsInvalidCoordinatesAndExpiredModelEvenForMotionUpdates() {
        for ((index, value) in listOf(0 to Float.NaN, 1 to 1.1f, 2 to 0f, 3 to -1f, 4 to 101f)) {
            val bad = box.copyOf().apply { this[index] = value }
            assertEquals(State.LOST, gate.accept(1, bad, 120_000_000))
            assertEquals(State.LOST, gate.accept(2, bad, 120_000_000))
        }
    }

    @Test fun unknownApkIsDiscardedBeforeOpeningArchive() {
        val parent = java.nio.file.Files.createTempDirectory("mimo-test").toFile()
        try {
            val result = runCatching { MimoBundle.install(parent, "unknown".byteInputStream()) }
            assertEquals(IllegalArgumentException::class.java, result.exceptionOrNull()?.javaClass)
            assertEquals(false, MimoBundle.ready(parent))
            assertEquals(false, File(parent, "mimo-import").exists())
        } finally {
            parent.deleteRecursively()
        }
    }
}
