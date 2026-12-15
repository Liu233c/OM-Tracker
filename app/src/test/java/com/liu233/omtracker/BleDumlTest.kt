package com.liu233.omtracker

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class BleDumlTest {
    private val heartbeat = byteArrayOf(85, 15, 4, -94, 2, 39, 1, 0, 0, 0, 0, 2, 0, 88, 25)
    private val attitude = ByteBuffer.allocate(49).order(ByteOrder.LITTLE_ENDIAN)
        .put(6, 0x80.toByte()).put(7, 0x10).put(11, 42).putFloat(24, 1f).array()

    @Test fun heartbeatHasExpectedChecksums() {
        assertArrayEquals(heartbeat, BleDuml.Frame(2, 39, 1, 0, 0, 0, byteArrayOf(2, 0)).encode())
    }

    @Test fun decoderRecoversAcrossNoiseBadCrcAndFragmentation() {
        val decoder = BleDuml.Decoder()
        val corruptHeader = heartbeat.clone().also { it[3] = 0 }
        val corruptFrame = heartbeat.clone().also { it[12] = 1 }
        val encoded = BleDuml.Frame(4, 2, 0x1234, 0, 4, 5, attitude).encode()
        val frames = mutableListOf<BleDuml.Frame>()
        decoder.accept(byteArrayOf(1, 2, 3) + corruptHeader + corruptFrame + encoded.take(5).toByteArray()) { frames.add(it) }
        assertTrue(frames.isEmpty())
        decoder.accept(encoded.drop(5).toByteArray() + heartbeat) { frames.add(it) }
        assertEquals(listOf(0x1234, 1), frames.map { it.seq })
        assertArrayEquals(attitude, frames.first().payload)
    }

    @Test fun decodeModeCalibrationAndRejectInvalidQuaternions() {
        val decoded = BleDuml.decodeAttitude0405(attitude)!!
        assertEquals(2, decoded.workMode)
        assertTrue(decoded.isCalibrating)
        assertEquals(42, decoded.calibProgress)
        assertEquals(0f, decoded.roll, 0.01f)
        assertNull(BleDuml.decodeAttitude0405(ByteArray(49)))
        assertNull(BleDuml.decodeAttitude0405(attitude.copyOf(39)))
        ByteBuffer.wrap(attitude).order(ByteOrder.LITTLE_ENDIAN).putFloat(24, Float.NaN)
        assertNull(BleDuml.decodeAttitude0405(attitude))
    }

    @Test fun votBoxUsesFirmwareAxesForBothPortraitAndLandscapeMounts() {
        val expected = listOf(
            floatArrayOf(.65f, .75f, .4f, .2f), floatArrayOf(.35f, .25f, .4f, .2f),
            floatArrayOf(.25f, .65f, .2f, .4f), floatArrayOf(.75f, .35f, .2f, .4f)
        )
        for (axis in 1..4) {
            var box = floatArrayOf()
            BleDuml.mapVotBox(axis, .25f, .65f, .2f, .4f) { x, y, w, h -> box = floatArrayOf(x, y, w, h) }
            assertArrayEquals(expected[axis - 1], box, 0.00001f)
        }
    }

    @Test fun mobile7LandscapeClampWithPortraitCameraCorrectsEachMeasuredDirection() {
        val axis = BleDuml.autoVotAxis(GimbalModel.OM7, 4, 0)
        BleDuml.mapVotBox(axis, .53f, .48f, .21f, .32f) { x, y, w, h ->
            assertArrayEquals(floatArrayOf(.48f, .47f, .32f, .21f), floatArrayOf(x, y, w, h), 1e-6f)
        }
    }

    @Test fun mobile7CompensatesDisplayRotationAndOtherModelsRespectCameraBuffer() {
        for (rotation in 0..3) {
            assertEquals(listOf(1, 3, 2, 4)[rotation], BleDuml.autoVotAxis(GimbalModel.OM7, 4, rotation))
            assertEquals(listOf(2, 4, 1, 3)[rotation], BleDuml.autoVotAxis(GimbalModel.OM7, 3, rotation))
            for (mount in 1..4) {
                for (model in GimbalModel.entries) {
                    if (mount <= 2) {
                        assertEquals(mount, BleDuml.autoVotAxis(model, mount, rotation))
                    } else if (model != GimbalModel.OM7) {
                        assertEquals(mount, BleDuml.autoVotAxis(model, mount, rotation, portraitBuffer = false))
                        assertEquals(if (mount == 4) 1 else 2,
                            BleDuml.autoVotAxis(model, mount, rotation, portraitBuffer = true))
                    }
                }
            }
        }
    }

    @Test fun votSizeCoordinatesAndStopFlag() {
        val profile = GimbalProfile(GimbalModel.OM7)
        assertFalse(profile.canTrack(83))
        assertTrue(profile.canTrack(84))
        for (valid in listOf(true, false)) {
            val payload = BleDuml.buildVotPayload(42, 720, 1280, valid, -1f, 2f, 0f, 1f)
            val buffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(42L, buffer.long)
            assertEquals(if (valid) 1 else 0, payload[14].toInt())
            assertEquals(0.01f, buffer.getFloat(20), 0f)
            assertEquals(0.99f, buffer.getFloat(24), 0f)
            assertEquals(0.02f, buffer.getFloat(28), 0f)
            assertEquals(0.98f, buffer.getFloat(32), 0f)
            assertEquals(81, BleDuml.Frame(2, 4, 1, 0x40, 0x23, profile.trackingCommand, payload).encode().size)
        }
    }
}
