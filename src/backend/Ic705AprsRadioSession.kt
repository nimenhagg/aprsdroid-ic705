// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.backend

import net.ab0oo.aprs.parser.APRSPacket
import org.aprsdroid.app.audio.Afsk1200PcmGenerator
import org.aprsdroid.app.audio.Ax25PacketEncoder
import org.aprsdroid.app.ic705.protocol.Ic705AudioPacketCodec
import org.aprsdroid.app.ic705.session.Ic705RadioSession
import org.aprsdroid.app.ic705.session.Ic705RxSession

private val pcmGenerator = Afsk1200PcmGenerator(sampleRateHz = Ic705AudioPacketCodec.SAMPLE_RATE_HZ)

internal fun encodeIc705AprsPcm(packet: APRSPacket): ShortArray =
    pcmGenerator.generateSamples(Ax25PacketEncoder.encode(packet))

/** Encodes on the APRS caller's thread before handing PCM to the WLAN session. */
internal class Ic705AprsRadioSession(
    private val session: Ic705RxSession,
    private val encodePcm: (APRSPacket) -> ShortArray = ::encodeIc705AprsPcm,
) : Ic705RadioSession by session {
    override fun transmit(packet: APRSPacket): Boolean = session.transmitPcm(encodePcm(packet))
}
