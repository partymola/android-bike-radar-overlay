// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Unit tests for [EnablingSequence.parseDisUtf8] - the Device Information
 *  Service string parsing used to read the radar's firmware revision. */
class EnablingSequenceDisParseTest {

    @Test fun `plain ascii revision parses`() {
        assertEquals("6.70", EnablingSequence.parseDisUtf8("6.70".toByteArray()))
    }

    @Test fun `nul padding and whitespace are stripped`() {
        assertEquals(
            "6.70",
            EnablingSequence.parseDisUtf8(byteArrayOf(0x36, 0x2E, 0x37, 0x30, 0x00, 0x00, 0x20)),
        )
    }

    @Test fun `empty or all-padding reads parse to null`() {
        assertNull(EnablingSequence.parseDisUtf8(ByteArray(0)))
        assertNull(EnablingSequence.parseDisUtf8(byteArrayOf(0x00, 0x00, 0x20)))
    }

    @Test fun `interior control bytes reject the read`() {
        assertNull(EnablingSequence.parseDisUtf8(byteArrayOf(0x36, 0x01, 0x37)))
    }

    @Test fun `implausibly long strings reject the read`() {
        assertNull(EnablingSequence.parseDisUtf8(ByteArray(40) { 0x41 }))
    }
}
