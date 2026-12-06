// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.MessagePacket
import org.aprsdroid.app.audio.Afsk1200PcmGenerator
import org.aprsdroid.app.audio.Ax25CallsignException
import org.aprsdroid.app.audio.Ax25PacketEncoder
import org.aprsdroid.app.backend.Ic705AprsRadioSession
import org.aprsdroid.app.ic705.protocol.Ic705AudioPacketCodec
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.AUDIO
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.CIV
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import net.ab0oo.aprs.parser.Parser
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import sivantoledo.ax25.Packet
import org.aprsdroid.app.awaitUntil
import org.junit.Test

class Ic705RxSessionTransmitTest {
    @Test
    fun transmitSendsPttOnAndStreamsAudioConcurrently() {
        val harness = SessionHarness()
        try {
            harness.advanceToReceiving()
            val civChannel = harness.factory.channel(Ic705ChannelRole.CIV)
            val audioChannel = harness.factory.channel(Ic705ChannelRole.AUDIO)

            val testAx25 = Packet(
                "APRS",
                "N0CALL",
                arrayOf("WIDE1-1"),
                Packet.AX25_CONTROL_APRS,
                Packet.AX25_PROTOCOL_NO_LAYER_3,
                "!4903.50N/07201.75W-Test APRS frame".toByteArray(Charsets.ISO_8859_1),
            )
            val packet = Parser.parseAX25(testAx25.bytesWithoutCRC())
            val started = harness.session.transmit(packet)
            assertTrue(started)
            assertTrue(harness.session.isTransmitting)

            // Verify CI-V frame was sent (PTT ON)
            val civSent = civChannel.sentPackets.filter {
                it.size > Ic705CivDatagramCodec.HEADER_SIZE &&
                    (it[0x10].toInt() and 0xff) == Ic705CivDatagramCodec.CIV_MARKER
            }
            assertTrue(civSent.isNotEmpty())

            awaitUntil { audioChannel.sentPackets.any(::looksLikeAudioPayload) }
        } finally {
            harness.close()
        }
    }

    @Test
    fun aprsAdapterAndCompatibilityEntrySendSameAudioAsDirectPcm() {
        val packet = testTxPacket()
        val directSamples = Afsk1200PcmGenerator(Ic705AudioPacketCodec.SAMPLE_RATE_HZ)
            .generateSamples(Ax25PacketEncoder.encode(packet))

        fun transmitAndCapture(transmit: (Ic705RxSession) -> Boolean): List<ByteArray> {
            SessionHarness(clock = TestClock()).use { harness ->
                harness.advanceToReceiving()
                val start = harness.trace.size
                assertTrue(transmit(harness.session))
                harness.emitCiv(2, 0xfb) // PTT ON ACK
                val civ = harness.factory.channel(CIV)
                assertTrue(civ.pttOffSent.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                harness.emitCiv(3, 0xfb) // PTT OFF ACK
                assertFalse(harness.session.isTransmitting)
                val pttFrames = civ.sentPackets.filter { frame ->
                    frame.size == Ic705CivDatagramCodec.HEADER_SIZE + 8 &&
                        frame[frame.lastIndex - 3] == 0x1c.toByte() &&
                        frame[frame.lastIndex - 2] == 0x00.toByte()
                }
                assertEquals(listOf(1, 0), pttFrames.map { it[it.lastIndex - 1].toInt() })

                val trace = harness.trace.drop(start)
                val pttSend = "send:CIV:size-${Ic705CivDatagramCodec.HEADER_SIZE + 8}"
                val on = trace.indexOf(pttSend)
                val off = trace.lastIndexOf(pttSend)
                assertTrue(
                    trace.toString(),
                    on >= 0 && on < trace.indexOf("send:AUDIO:audio") && trace.lastIndexOf("send:AUDIO:audio") < off,
                )
                return harness.factory.channel(AUDIO).sentPackets.filter(::looksLikeAudioPayload)
            }
        }

        val expected = transmitAndCapture { it.transmitPcm(directSamples) }
        assertTrue(expected.isNotEmpty())
        val compatibility = transmitAndCapture { it.transmit(packet) }
        val adapted = transmitAndCapture { Ic705AprsRadioSession(it).transmit(packet) }
        for (actual in listOf(compatibility, adapted)) {
            assertEquals(expected.size, actual.size)
            expected.zip(actual).forEach { (expectedDatagram, actualDatagram) ->
                assertArrayEquals(expectedDatagram, actualDatagram)
            }
        }
    }

    @Test
    fun aprsEntrypointsStillEncodeBeforeSessionRejectsTransmit() {
        SessionHarness(clock = TestClock()).use { harness ->
            val invalid = APRSPacket("BG7XXXX", "APRS", arrayListOf(), MessagePacket("TARGET", "hello", "1"))
            for (entry in listOf(harness.session, Ic705AprsRadioSession(harness.session))) {
                assertThrows(Ax25CallsignException::class.java) { entry.transmit(invalid) }
                assertFalse(entry.transmit(testTxPacket()))
            }
        }
    }

    @Test
    fun blockedAprsEncodingOnCallerThreadAllowsIncomingPcm() {
        val sink = CountingPcmSink()
        SessionHarness(audioSink = sink, clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            val encodingStarted = CountDownLatch(1)
            val resumeEncoding = CountDownLatch(1)
            val packet = testTxPacket()
            val transmit = FutureTask {
                val caller = Thread.currentThread()
                Ic705AprsRadioSession(harness.session) { input ->
                    assertEquals(caller, Thread.currentThread())
                    encodingStarted.countDown()
                    assertTrue(resumeEncoding.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    Afsk1200PcmGenerator(Ic705AudioPacketCodec.SAMPLE_RATE_HZ)
                        .generateSamples(Ax25PacketEncoder.encode(input))
                }.transmit(packet)
            }
            Thread(transmit, "APRS test caller").start()
            try {
                assertTrue(encodingStarted.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertFalse(transmit.isDone)
                assertFalse(harness.session.isTransmitting)
                val writesBefore = sink.writeCount.get()
                harness.factory.channel(AUDIO).emit(audioDatagram(audioSequence = 2, pcmSample = 2))
                harness.flushAudio()
                harness.drain()
                assertEquals(writesBefore + 1, sink.writeCount.get())
                assertFalse(transmit.isDone)
            } finally {
                resumeEncoding.countDown()
            }
            assertTrue(transmit.get(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            harness.emitCiv(2, 0xfb)
            assertTrue(harness.factory.channel(CIV).pttOffSent.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            harness.emitCiv(3, 0xfb)
        }
    }

    @Test
    fun transmitWithCustomCivAddressUsesConfiguredAddressInPttFrame() {
        val customConfig = Ic705RxSessionConfig(
            radioAddress = RADIO_ADDRESS.address,
            controlPort = RADIO_ADDRESS.port,
            username = "N0CALL",
            password = "test-password",
            autoReconnect = false,
            timing = quietTiming(),
            radioCivAddress = 0xA2, // e.g. IC-9700
        )
        val harness = SessionHarness(config = customConfig)
        try {
            harness.advanceToReceiving()
            val civChannel = harness.factory.channel(Ic705ChannelRole.CIV)

            val testAx25 = Packet(
                "APRS",
                "N0CALL",
                arrayOf("WIDE1-1"),
                Packet.AX25_CONTROL_APRS,
                Packet.AX25_PROTOCOL_NO_LAYER_3,
                "!4903.50N/07201.75W-Custom CI-V test".toByteArray(Charsets.ISO_8859_1),
            )
            val packet = Parser.parseAX25(testAx25.bytesWithoutCRC())
            val started = harness.session.transmit(packet)
            assertTrue(started)

            // Verify CI-V frame was sent with radioAddress 0xA2
            val civSent = civChannel.sentPackets.filter {
                it.size > Ic705CivDatagramCodec.HEADER_SIZE &&
                    (it[0x10].toInt() and 0xff) == Ic705CivDatagramCodec.CIV_MARKER
            }
            assertTrue(civSent.isNotEmpty())
            val firstCivFrame = civSent.first()
            val frameOffset = Ic705CivDatagramCodec.HEADER_SIZE
            assertEquals(0xFE.toByte(), firstCivFrame[frameOffset])
            assertEquals(0xFE.toByte(), firstCivFrame[frameOffset + 1])
            assertEquals(0xA2.toByte(), firstCivFrame[frameOffset + 2]) // Custom CI-V address 0xA2!
            assertEquals(0xE0.toByte(), firstCivFrame[frameOffset + 3]) // Controller address 0xE0
            assertEquals(0x1C.toByte(), firstCivFrame[frameOffset + 4]) // Transceiver status
            assertEquals(0x00.toByte(), firstCivFrame[frameOffset + 5]) // PTT
            assertEquals(0x01.toByte(), firstCivFrame[frameOffset + 6]) // PTT ON
            assertEquals(0xFD.toByte(), firstCivFrame[frameOffset + 7]) // Terminator
        } finally {
            harness.close()
        }
    }
}
