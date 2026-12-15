package com.liu233.omtracker

import org.junit.Assert.*
import org.junit.Test

class GimbalDiscoveryTest {
    @Test fun supportedNamesUseProductBoundaries() {
        val cases = mapOf(
            "OM7-40GWGN" to GimbalModel.OM7,
            "dji osmo mobile 7p" to GimbalModel.OM7P,
            "OM7P-1234" to GimbalModel.OM7P,
            "DJI OM 6" to GimbalModel.OM6,
            "OMSE-Liu" to GimbalModel.OMSE,
            "Osmo Mobile SE" to GimbalModel.OMSE
        )
        for ((name, model) in cases) assertEquals(model, GimbalDeviceMatcher.identify("a", name)?.model)
        for (name in listOf("OM70", "OM7Pro", "My OM7", "DJI Mic", "AirPods", "OM", "")) {
            assertNull(GimbalDeviceMatcher.identify("a", name))
        }
    }

    @Test fun mergeLateResponseAndSuppressUnknownServices() {
        val scan = GimbalDiscovery("b", emptyMap())
        assertFalse(scan.observe("a", null, null, -35, true))
        assertFalse(scan.observe("c", "Lamp", null, -35, true))
        assertTrue(scan.observe("a", "OM7-40GWGN", "old", -40, false))
        assertFalse(scan.observe("a", "OM7-40GWGN", null, -45, false))
        assertTrue(scan.observe("b", null, "OMSE-Liu", -90, true))
        assertEquals(listOf("b", "a"), scan.results().map { it.target.address })
        assertEquals("40GWGN", scan.results().last().target.code)
        assertTrue(scan.observe("a", null, null, -85, false))
        assertEquals(2, scan.results().size)
        assertEquals("信号弱", scan.results().last().signal)
    }

    @Test fun renamedRequiresExactSearchOrVerifiedAddress() {
        val custom = GimbalDiscovery("", emptyMap(), "My Gimbal")
        assertFalse(custom.observe("1", "My Gimbal 2", null, -30, true))
        assertFalse(custom.observe("1", "OM7-1234", "My Gimbal", -30, true))
        assertTrue(custom.observe("1", "My Gimbal", null, -30, false))
        val saved = custom.results().single().target
        val normal = GimbalDiscovery("1", mapOf("1" to saved))
        assertTrue(normal.observe("1", "My Gimbal", null, -40, false))
        assertFalse(normal.observe("2", "My Gimbal", null, -40, true))
        assertTrue(normal.results().single().verified)
    }

    @Test fun series7WithExtraSuffixRetainsBodyIdAcrossPackets() {
        val scan = GimbalDiscovery("", emptyMap())
        assertTrue(scan.observe("a", "OM7-AB12CD-1", null, -42, true))
        assertFalse(scan.observe("a", null, "OM7", -41, false))
        assertEquals("AB12CD", scan.results().single().target.code)
    }

    @Test fun noTruncationOrNameBasedMerging() {
        val scan = GimbalDiscovery("", emptyMap())
        repeat(11) { scan.observe(it.toString(), "OM7", null, -80 + it * 4, false) }
        assertEquals(11, scan.results().size)
        assertEquals("信号强", scan.results().first().signal)
    }
}
