// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.AUDIO
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.CIV
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import net.ab0oo.aprs.parser.Parser
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagram
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import sivantoledo.ax25.Packet
import org.aprsdroid.app.awaitUntil
import org.junit.Test

class Ic705RxSessionLifecycleTest {
    @Test
    fun closeDuringTransmitKeepsCivAliveUntilRadioConfirmsRelease() {
        val harness = SessionHarness()
        val closed = CountDownLatch(1)
        try {
            harness.advanceToReceiving()
            val civ = harness.factory.channel(Ic705ChannelRole.CIV)
            val packet = Parser.parseAX25(
                Packet("APRS", "N0CALL", emptyArray(), Packet.AX25_CONTROL_APRS,
                    Packet.AX25_PROTOCOL_NO_LAYER_3, "!4903.50N/07201.75W-Close test".toByteArray(),
                ).bytesWithoutCRC(),
            )
            fun emitCiv(sequence: Int, vararg command: Int) {
                val frame = (listOf(0xfe, 0xfe, 0xe0, 0xa4) + command.toList() + 0xfd)
                    .map(Int::toByte).toByteArray()
                civ.emit(Ic705CivDatagramCodec.encode(Ic705CivDatagram(
                    type = 0, sequence = sequence, senderId = CIV_RADIO_ID, receiverId = CIV_LOCAL_ID,
                    civSequence = sequence, civFrame = frame,
                )))
                harness.drain()
            }
            assertTrue(harness.session.transmit(packet))
            harness.session.close { closed.countDown() }
            harness.drain()
            assertTrue(civ.isOpen)
            assertEquals(1L, closed.count)

            // This ACK can belong to the earlier ON command. It must not close CI-V.
            emitCiv(2, 0xfb)
            assertTrue(civ.isOpen)
            assertTrue(harness.session.isTransmitting)
            emitCiv(3, 0x1c, 0x00, 0x00)

            assertTrue(closed.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertFalse(civ.isOpen)
            assertFalse(harness.session.isTransmitting)
        } finally {
            harness.close()
        }
    }

    @Test
    fun stopQueuedBeforeCloseCannotReplaceTerminalCompletion() {
        val executor = DeferredExecuteScheduler()
        SessionHarness(injectedControlExecutor = executor).use { harness ->
            harness.advanceToReceiving()
            assertTrue(harness.session.transmit(testTxPacket()))

            executor.deferNextExecute = true
            harness.session.stop()

            val firstClose = CountDownLatch(1)
            val secondClose = CountDownLatch(1)
            harness.session.close { firstClose.countDown() }
            harness.session.close { secondClose.countDown() }
            harness.drain()
            executor.releaseDeferred()
            harness.drain()

            assertTrue(harness.factory.channel(CIV).isOpen)
            assertEquals(1L, firstClose.count)
            harness.emitCiv(2, 0xfb)
            harness.emitCiv(3, 0x1c, 0x00, 0x00)

            assertTrue(firstClose.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(secondClose.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(harness.factory.awaitAllClosed())
            assertFalse(harness.session.isTransmitting)
        }
    }

    @Test
    fun closeWithoutPttReplyKeepsReleaseUnconfirmed() {
        val harness = SessionHarness()
        val closed = CountDownLatch(1)
        try {
            harness.advanceToReceiving()
            val packet = Parser.parseAX25(
                Packet("APRS", "N0CALL", emptyArray(), Packet.AX25_CONTROL_APRS,
                    Packet.AX25_PROTOCOL_NO_LAYER_3, "!4903.50N/07201.75W-Close test".toByteArray(),
                ).bytesWithoutCRC(),
            )
            assertTrue(harness.session.transmit(packet))
            harness.session.close { closed.countDown() }
            assertTrue(closed.await(5, TimeUnit.SECONDS))
            assertTrue(harness.factory.allChannels().none { it.isOpen })
            assertTrue(harness.session.isTransmitting)
        } finally {
            harness.close()
        }
    }

    @Test
    fun closeCallbackRegisteredAfterCompletionRunsImmediately() {
        SessionHarness().use { harness ->
            harness.advanceToReceiving()
            val firstClose = CountDownLatch(1)
            val lateClose = CountDownLatch(1)

            harness.session.close { firstClose.countDown() }
            assertTrue(firstClose.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))

            harness.session.close { lateClose.countDown() }
            assertTrue(lateClose.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(harness.factory.allChannels().none { it.isOpen })
        }
    }

    @Test
    fun blockedPttSendDoesNotBlockIncomingRxFramesOrOverflowAudioQueue() {
        val sink = CountingPcmSink()
        val harness = SessionHarness(audioSink = sink)
        lateinit var civ: FakeChannel
        val txFinished = CountDownLatch(1)
        try {
            harness.advanceToReceiving()
            val audio = harness.factory.channel(Ic705ChannelRole.AUDIO)
            civ = harness.factory.channel(Ic705ChannelRole.CIV)
            civ.installSendBlock()
            val packet = Parser.parseAX25(
                Packet(
                    "APRS",
                    "N0CALL",
                    arrayOf("WIDE1-1"),
                    Packet.AX25_CONTROL_APRS,
                    Packet.AX25_PROTOCOL_NO_LAYER_3,
                    "!4903.50N/07201.75W-TX isolation".toByteArray(Charsets.ISO_8859_1),
                ).bytesWithoutCRC(),
            )
            val txThread = Thread {
                try {
                    harness.session.transmit(packet)
                } finally {
                    txFinished.countDown()
                }
            }
            txThread.start()
            val sendStarted = requireNotNull(civ.sendStarted)
            assertTrue(sendStarted.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))

            repeat(3) { sequence ->
                audio.emit(audioDatagram(audioSequence = sequence + 2, pcmSample = sequence))
            }
            val rxProgressedDuringTransmit = try {
                awaitUntil(TimeUnit.MILLISECONDS.toMillis(300)) {
                    sink.writeCount.get() == 4
                }
                true
            } catch (_: Throwable) {
                false
            }
            civ.releaseSend?.countDown()
            assertTrue(txFinished.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue("RX should continue while TX send is blocked", rxProgressedDuringTransmit)
            assertTrue(harness.issues.none { it.code == Ic705RxSessionIssueCode.AUDIO_QUEUE_OVERFLOW })
        } finally {
            civ.releaseSend?.countDown()
            harness.close()
        }
    }

    @Test
    fun audioQueueOverflowDropsOldestWithoutResettingAudio() {
        val sink = BlockingPcmSink()
        val resets = CopyOnWriteArrayList<Ic705AudioReset>()
        val harness = SessionHarness(audioSink = sink, onAudioReset = resets::add)
        try {
            harness.advanceToStreamsReady()
            val audio = harness.factory.channel(Ic705ChannelRole.AUDIO)
            audio.emit(audioDatagram(audioSequence = 2, pcmSample = 2))
            assertTrue(sink.writeStarted.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))

            repeat(8) { index ->
                audio.emit(audioDatagram(audioSequence = index + 3, pcmSample = index + 3))
            }
            awaitUntil(TimeUnit.SECONDS.toMillis(BARRIER_TIMEOUT_SECONDS)) {
                harness.issues.count { it.code == Ic705RxSessionIssueCode.AUDIO_DROP_OLDEST } >= 3
            }
            assertTrue(harness.issues.none { it.code == Ic705RxSessionIssueCode.AUDIO_QUEUE_OVERFLOW })

            sink.releaseWrite.countDown()
            awaitUntil(TimeUnit.SECONDS.toMillis(BARRIER_TIMEOUT_SECONDS)) {
                sink.writeCount.get() >= 4
            }
            assertTrue("queued audio should continue after oldest frames are dropped", sink.writeCount.get() >= 4)
            assertTrue(
                "queue overflow must not reset audio",
                resets.none { it.reason == Ic705AudioResetReason.AUDIO_QUEUE_OVERFLOW },
            )
        } finally {
            sink.releaseWrite.countDown()
            harness.close()
        }
    }

    @Test
    fun closeCallbackWaitsForBlockedPcmWriteAndQueuedAudioDoesNotRunAfterClose() {
        val sink = BlockingPcmSink()
        val harness = SessionHarness(audioSink = sink)
        val closed = CountDownLatch(1)
        try {
            val audio = harness.advanceToStreamsReady()
            audio.emit(audioDatagram(audioSequence = 1, pcmSample = 0x1234))
            assertTrue(sink.writeStarted.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))

            // This packet must remain behind the blocked write until close advances
            // the session generation and clears the old audio work queue.
            audio.emit(audioDatagram(audioSequence = 2, pcmSample = 0x5678))
            harness.session.close { closed.countDown() }

            assertFalse(closed.await(100, TimeUnit.MILLISECONDS))
            assertEquals(1, sink.writeCount.get())

            sink.releaseWrite.countDown()
            assertTrue(closed.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(harness.factory.awaitAllClosed())
            assertEquals(1, sink.writeCount.get())
        } finally {
            sink.releaseWrite.countDown()
            harness.close()
        }
    }

    @Test
    fun closeFromAudioDiscontinuityWaitsForPostGapWriteAndDropsQueuedAudio() {
        val sink = BlockingPcmSink(blockOnWrite = 2)
        val resetStarted = CountDownLatch(1)
        val allowClose = CountDownLatch(1)
        val closed = CountDownLatch(1)
        lateinit var harness: SessionHarness
        harness = SessionHarness(audioSink = sink, onAudioReset = { reset ->
            if (reset.reason == Ic705AudioResetReason.UDP_DISCONTINUITY) {
                resetStarted.countDown()
                allowClose.await()
                harness.session.close { closed.countDown() }
            }
        })
        try {
            harness.advanceToReceiving()
            harness.queueAudio(10)
            assertTrue(resetStarted.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(1, sink.writeCount.get())
            harness.queueAudio(11)
            assertEquals(1, harness.queuedAudioCount())

            allowClose.countDown()
            assertTrue(sink.writeStarted.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertFalse(closed.await(100, TimeUnit.MILLISECONDS))

            sink.releaseWrite.countDown()
            assertTrue(closed.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(harness.factory.awaitAllClosed())
            assertEquals(2, sink.writeCount.get())
            assertEquals(0, harness.queuedAudioCount())
        } finally {
            allowClose.countDown()
            sink.releaseWrite.countDown()
            harness.close()
        }
    }
}
