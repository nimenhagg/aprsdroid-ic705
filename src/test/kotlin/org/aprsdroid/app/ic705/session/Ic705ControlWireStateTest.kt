// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import org.aprsdroid.app.ic705.protocol.Ic705AuthPacketHeader
import org.aprsdroid.app.ic705.protocol.Ic705ConnectionInfoAnnouncement
import org.aprsdroid.app.ic705.protocol.Ic705ConnectionInfoCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class Ic705ControlWireStateTest {
    @Test
    fun loginAdvancesOnlyTheWfviewSequence() {
        val wfview = Ic705ControlWireState(Ic705RxWireProfile.WFVIEW)
        assertEquals(0x30, wfview.loginInnerSequence())
        assertEquals(0x31, wfview.nextInnerSequence())

        val rigplane = Ic705ControlWireState(Ic705RxWireProfile.RIGPLANE_DIAGNOSTIC)
        assertEquals(0, rigplane.loginInnerSequence())
        assertEquals(0, rigplane.nextInnerSequence())
        assertEquals(1, rigplane.nextInnerSequence())
    }

    @Test
    fun sequenceReturnsPreviousValueAndWrapsAtSixteenBits() {
        val wire = Ic705ControlWireState(Ic705RxWireProfile.RIGPLANE_DIAGNOSTIC)
        repeat(0xffff) { wire.nextInnerSequence() }
        assertEquals(0xffff, wire.nextInnerSequence())
        assertEquals(0, wire.nextInnerSequence())
        assertEquals(1, wire.nextInnerSequence())
    }

    @Test
    fun closeAndReopenResetAnnouncementTokensAndSequence() {
        val wire = Ic705ControlWireState(Ic705RxWireProfile.WFVIEW)
        wire.reset(initialTokenRequest = 0x1234)
        wire.updateRadioToken(42)
        assertEquals(0x1234, wire.tokenRequest)
        assertEquals(42, wire.radioToken)
        val announcement = Ic705ConnectionInfoAnnouncement(
            header = Ic705AuthPacketHeader(0, 0, 1, 2, 0x03, 0, 0, 0x5678, 99),
            radioIdentityBlock = ByteArray(Ic705ConnectionInfoCodec.IDENTITY_BLOCK_SIZE),
            radioName = "IC-705",
            isBusy = false,
            busyClientName = null,
        )
        wire.acceptAnnouncement(announcement)
        assertSame(announcement, wire.connectionAnnouncement)
        assertEquals(0x5678, wire.tokenRequest)
        assertEquals(99, wire.radioToken)
        wire.nextInnerSequence()

        wire.reset()
        assertNull(wire.connectionAnnouncement)
        assertEquals(0, wire.tokenRequest)
        assertEquals(0, wire.radioToken)
        assertEquals(0x30, wire.nextInnerSequence())

        wire.reset(initialTokenRequest = 0x4321)
        assertNull(wire.connectionAnnouncement)
        assertEquals(0x4321, wire.tokenRequest)
        assertEquals(0, wire.radioToken)
        assertEquals(0x30, wire.loginInnerSequence())
    }
}
