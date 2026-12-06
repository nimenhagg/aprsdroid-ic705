// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.MessagePacket
import org.aprsdroid.app.audio.Afsk1200PcmGenerator
import org.aprsdroid.app.audio.Ax25CallsignException
import org.aprsdroid.app.audio.Ax25PacketEncoder
import org.aprsdroid.app.audio.PcmEncoding
import org.aprsdroid.app.audio.PcmFormat
import org.aprsdroid.app.audio.PcmSink
import org.aprsdroid.app.backend.Ic705AprsRadioSession
import org.aprsdroid.app.ic705.protocol.Ic705AudioPacketCodec
import org.aprsdroid.app.ic705.protocol.Ic705ConnectionInfoCodec
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacket
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec
import org.aprsdroid.app.ic705.protocol.Ic705HandshakeCodec
import org.aprsdroid.app.ic705.protocol.Ic705PingPacket
import org.aprsdroid.app.ic705.protocol.Ic705WireByteOrder
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.AUDIO
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.CIV
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.CONTROL
import org.aprsdroid.app.ic705.transport.Ic705DatagramChannel
import org.aprsdroid.app.ic705.transport.Ic705DatagramChannelFactory
import org.aprsdroid.app.ic705.transport.Ic705ReceivedDatagram
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import net.ab0oo.aprs.parser.Parser
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagram
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import sivantoledo.ax25.Packet
import org.aprsdroid.app.awaitUntil
import org.junit.Test

class Ic705RxSessionTest {
    @Test
    fun healthyWatchdogTickAfterFirstAudioDoesNotStartRecovery() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            val timeReads = harness.clockReads()
            assertEquals(emptyList<String>(), harness.watchdogTick(1_001L))
            assertEquals(timeReads + 1, harness.clockReads())
        }
    }
    @Test
    fun watchdogSkipsChannelsWithoutRemoteId() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.session.start()
            harness.drain()
            assertEquals(emptyList<String>(), harness.watchdogTick(1_101L))
            assertEquals(Ic705RxSessionEngine.Phase.CONTROL_DISCOVERY, harness.session.state.phase)
            harness.session.stop()
            harness.drain()
            assertTrue(harness.tasks(watchdogTiming().watchdogPeriodMillis).isEmpty())
        }
    }

    @Test
    fun controlTimeoutWinsOverBothStreamTimeouts() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            assertEquals(emptyList<String>(), harness.watchdogTick(1_100L))

            val events = harness.watchdogTick(1_101L)
            assertEquals("phase:RECONNECT_WAIT:CONTROL timeout", events.first())
            assertEquals(emptyList<String>(), events.recoveries())
            assertEquals(setOf("close:CONTROL", "close:CIV", "close:AUDIO"), events.filter { it.startsWith("close:") }.toSet())
            assertEquals("CONTROL timeout", harness.session.state.failureReason)
        }
    }

    @Test
    fun civStartEndsTickButWaitingAllowsAudioToStart() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            harness.refresh(CONTROL, 1_101L)
            assertEquals(listOf("recovery:CIV:STARTED:1:101"), harness.watchdogTick(1_101L).recoveries())
            assertEquals(listOf("recovery:AUDIO:STARTED:1:102"), harness.watchdogTick(1_102L).recoveries())
        }
    }

    @Test
    fun civSuccessAtDeadlineIsFollowedByAudioStartInSameTick() {
        SessionHarness(clock = TestClock()).use { harness ->
            val timing = watchdogTiming()
            harness.advanceToReceiving()
            harness.refresh(AUDIO, 1_010L)
            harness.refresh(CONTROL, 1_101L)
            val start = harness.watchdogTick(1_101L)
            assertEquals(
                listOf(
                    "cancel:${timing.pingPeriodMillis}", "cancel:${timing.idleCheckPeriodMillis}",
                    "recovery:CIV:STARTED:1:101", discoverySend(CIV), "schedule:${timing.discoveryPeriodMillis}",
                ),
                start,
            )
            assertTrue(harness.tasks(timing.discoveryTimeoutMillis).isEmpty())
            val oldDiscovery = harness.tasks(timing.discoveryPeriodMillis).single()
            assertEquals(emptyList<String>(), harness.watchdogTick(1_110L))
            harness.refresh(CIV, 1_121L)
            assertEquals(
                listOf(
                    "cancel:${timing.discoveryPeriodMillis}", "send:CIV:ping", "schedule:${timing.pingPeriodMillis}",
                    "schedule:${timing.idleCheckPeriodMillis}", "recovery:CIV:SUCCEEDED:1:0",
                    "cancel:${timing.pingPeriodMillis}", "reset:STREAM_RECOVERY", "recovery:AUDIO:STARTED:1:111",
                    discoverySend(AUDIO), "schedule:${timing.discoveryPeriodMillis}",
                ),
                harness.watchdogTick(1_121L),
            )
            assertTrue(oldDiscovery.isCancelled)
            assertEquals(2, harness.tasks(timing.idleCheckPeriodMillis).size)
            val offset = harness.trace.size
            repeat(2) { harness.runTasks(*harness.tasks(timing.pingPeriodMillis).toTypedArray()) }
            assertEquals(
                listOf("send:CONTROL:ping", "send:CIV:ping", "send:CONTROL:ping", "send:CIV:ping"),
                harness.trace.drop(offset),
            )
        }
    }

    @Test
    fun civRecoveryInProfileWithoutTrackedIdleRestoresPingOnly() {
        SessionHarness(clock = TestClock(), wireProfile = Ic705RxWireProfile.RIGPLANE_DIAGNOSTIC).use { harness ->
            val timing = watchdogTiming()
            harness.advanceToReceiving()
            harness.refresh(CONTROL, 1_101L)
            harness.refresh(AUDIO, 1_101L)
            assertEquals(listOf("recovery:CIV:STARTED:1:101"), harness.watchdogTick(1_101L).recoveries())
            harness.refresh(CIV, 1_102L)
            assertEquals(
                listOf(
                    "cancel:${timing.discoveryPeriodMillis}", "send:CIV:ping", "schedule:${timing.pingPeriodMillis}",
                    "recovery:CIV:SUCCEEDED:1:0",
                ),
                harness.watchdogTick(1_102L),
            )
            assertTrue(harness.tasks(timing.idleCheckPeriodMillis).isEmpty())
        }
    }

    @Test
    fun audioRecoveryDropsPcmUntilDiscoveryRebuildsReceiver() {
        val sink = CountingPcmSink()
        val queueSizesAtReset = mutableListOf<Int>()
        lateinit var harness: SessionHarness
        harness = SessionHarness(clock = TestClock(), audioSink = sink, onAudioReset = {
            if (it.reason == Ic705AudioResetReason.STREAM_RECOVERY) queueSizesAtReset += harness.queuedAudioCount()
        })
        harness.use {
            val timing = watchdogTiming()
            harness.advanceToReceiving()
            assertEquals(1, sink.writeCount.get())
            harness.refresh(CONTROL, 1_101L)
            harness.refresh(CIV, 1_101L)
            harness.withAudioWorkerBlocked {
                harness.queueAudio(2)
                assertEquals(
                    listOf(
                        "cancel:${timing.pingPeriodMillis}", "reset:STREAM_RECOVERY", "recovery:AUDIO:STARTED:1:101",
                        discoverySend(AUDIO), "schedule:${timing.discoveryPeriodMillis}",
                    ),
                    harness.watchdogTick(1_101L),
                )
                assertEquals(listOf(1), queueSizesAtReset)
                assertEquals(0, harness.queuedAudioCount())
            }
            val oldDiscovery = harness.tasks(timing.discoveryPeriodMillis).single()
            harness.setTime(1_102L)
            harness.emitAudio(3)
            assertEquals(1, sink.writeCount.get())
            assertEquals(emptyList<String>(), harness.watchdogTick(1_102L))
            harness.refresh(AUDIO, 1_121L)
            assertEquals(
                listOf(
                    "cancel:${timing.discoveryPeriodMillis}", "send:AUDIO:ping", "schedule:${timing.pingPeriodMillis}",
                    "recovery:AUDIO:SUCCEEDED:1:0",
                ),
                harness.watchdogTick(1_121L),
            )
            assertTrue(oldDiscovery.isCancelled)
            harness.discover(AUDIO)
            harness.setTime(1_122L)
            harness.emitAudio(4)
            harness.refresh(CONTROL, 1_222L)
            harness.refresh(CIV, 1_222L)
            assertEquals(emptyList<String>(), harness.watchdogTick(1_222L))
            assertEquals(2, sink.writeCount.get())
            val offset = harness.trace.size
            repeat(2) { harness.runTasks(*harness.tasks(timing.pingPeriodMillis).toTypedArray()) }
            assertEquals(2, harness.trace.drop(offset).count { it == "send:AUDIO:ping" })
            assertTrue(harness.tasks(timing.discoveryPeriodMillis).isEmpty())
        }
    }

    @Test
    fun diagnosticAudioRecoveryRebuildsReceiverOnDuplicateDiscovery() {
        val sink = CountingPcmSink()
        SessionHarness(
            clock = TestClock(),
            audioSink = sink,
            wireProfile = Ic705RxWireProfile.RIGPLANE_DIAGNOSTIC,
        ).use { harness ->
            harness.advanceToReceiving()
            harness.refresh(CONTROL, 1_101L)
            harness.refresh(CIV, 1_101L)
            harness.withAudioWorkerBlocked {
                harness.queueAudio(2)
                assertEquals(
                    listOf(
                        "reset:STREAM_RECOVERY",
                        "recovery:AUDIO:STARTED:1:101",
                        discoverySend(AUDIO),
                        "schedule:" + watchdogTiming().discoveryPeriodMillis,
                    ),
                    harness.watchdogTick(1_101L),
                )
            }

            val audio = harness.factory.channel(Ic705ChannelRole.AUDIO)
            val readyCount = audio.sentPackets.count {
                it.size == Ic705ControlPacketCodec.PACKET_SIZE &&
                    Ic705ControlPacketCodec.decode(it).type ==
                    Ic705ControlPacketCodec.TYPE_READY
            }
            harness.discover(AUDIO)
            val newReadyCount = audio.sentPackets.count {
                it.size == Ic705ControlPacketCodec.PACKET_SIZE &&
                    Ic705ControlPacketCodec.decode(it).type ==
                    Ic705ControlPacketCodec.TYPE_READY
            }
            assertEquals(readyCount, newReadyCount)
            assertEquals(1, sink.writeCount.get())

            harness.emitAudio(3)
            assertEquals(2, sink.writeCount.get())
        }
    }

    @Test
    fun civAndAudioExhaustTwoAttemptsAtExactDeadlinesBeforeFailingSession() {
        for (role in listOf(CIV, AUDIO)) {
            SessionHarness(clock = TestClock()).use { harness ->
                val timing = watchdogTiming()
                harness.advanceToReceiving()
                if (role == CIV) harness.refresh(AUDIO, 1_020L)
                harness.refresh(CONTROL, 1_101L)
                if (role == AUDIO) harness.refresh(CIV, 1_101L)
                assertEquals(listOf("recovery:$role:STARTED:1:101"), harness.watchdogTick(1_101L).recoveries())
                val firstDiscovery = harness.tasks(timing.discoveryPeriodMillis).single()
                assertEquals(emptyList<String>(), harness.watchdogTick(1_120L))
                val retry = harness.watchdogTick(1_121L)
                assertEquals(
                    listOf("cancel:${timing.discoveryPeriodMillis}") +
                        (if (role == AUDIO) listOf("reset:STREAM_RECOVERY") else emptyList()) +
                        listOf("recovery:$role:STARTED:2:121", discoverySend(role), "schedule:${timing.discoveryPeriodMillis}"),
                    retry,
                )
                assertTrue(firstDiscovery.isCancelled)
                assertTrue(harness.tasks(timing.discoveryTimeoutMillis).isEmpty())
                val secondDiscovery = harness.tasks(timing.discoveryPeriodMillis).single()
                val offset = harness.trace.size
                harness.runTasks(secondDiscovery)
                assertEquals(listOf(discoverySend(role)), harness.trace.drop(offset))
                val beforeDeadline = harness.watchdogTick(1_140L).recoveries()
                assertEquals(if (role == CIV) listOf("recovery:AUDIO:STARTED:1:120") else emptyList<String>(), beforeDeadline)
                assertEquals(
                    listOf("recovery:$role:ESCALATED:2:141", "phase:RECONNECT_WAIT:$role timeout"),
                    harness.watchdogTick(1_141L).take(2),
                )
                assertTrue(secondDiscovery.isCancelled)
            }
        }
    }

    @Test
    fun pendingPttReleaseAndPostAckGraceSuppressActiveAudioRecovery() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            harness.refresh(CONTROL, 1_101L)
            harness.refresh(CIV, 1_101L)
            assertEquals(listOf("recovery:AUDIO:STARTED:1:101"), harness.watchdogTick(1_101L).recoveries())
            val audio = harness.factory.channel(AUDIO)
            val civ = harness.factory.channel(CIV)
            audio.installSendBlock()
            try {
                assertTrue(harness.session.transmit(testTxPacket()))
                assertTrue(audio.sendStarted!!.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                harness.emitCiv(2, 0xfb) // The ON ACK arrives while TX is still streaming.
                harness.refresh(AUDIO, 1_102L)
                assertEquals(emptyList<String>(), harness.watchdogTick(1_102L))
            } finally {
                audio.releaseSend!!.countDown()
            }

            assertTrue(civ.pttOffSent.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertTrue(harness.session.isTransmitting)
            harness.setTime(1_120L)
            harness.emitCiv(3, 0xfa) // Retry OFF but leave release unconfirmed.
            assertTrue(harness.session.isTransmitting)
            val txPacketsAfterOff = audio.sentPackets.count(::looksLikeAudioPayload)
            assertEquals(emptyList<String>(), harness.watchdogTick(1_121L))
            assertEquals(txPacketsAfterOff, audio.sentPackets.count(::looksLikeAudioPayload))

            harness.setTime(1_130L)
            harness.emitCiv(4, 0xfb)
            assertFalse(harness.session.isTransmitting)
            assertEquals(emptyList<String>(), harness.watchdogTick(1_159L))
            assertEquals(listOf("recovery:AUDIO:SUCCEEDED:1:58"), harness.watchdogTick(1_160L).recoveries())
        }
    }

    @Test
    fun civTimeoutWhilePttMayBeAssertedEscalatesAndWaitsForRadioRelease() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            val audio = harness.factory.channel(AUDIO)
            val civ = harness.factory.channel(CIV)
            audio.installSendBlock()
            try {
                assertTrue(harness.session.transmit(testTxPacket()))
                assertTrue(audio.sendStarted!!.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                harness.refresh(CONTROL, 1_101L)
                assertEquals(listOf("recovery:CIV:ESCALATED:0:101"), harness.watchdogTick(1_101L).recoveries())
                assertTrue(civ.pttOffSent.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                assertTrue(civ.isOpen)
                assertTrue(harness.session.isTransmitting)
                harness.emitCiv(2, 0xfb) // Could be the delayed ON ACK.
                assertTrue(harness.session.isTransmitting)
                assertTrue(civ.isOpen)
                assertTrue("CI-V must query PTT state", civ.sentPackets.any {
                    it.size == Ic705CivDatagramCodec.HEADER_SIZE + 7 && it.takeLast(3) == pttQuerySuffix
                })
                harness.emitCiv(3, 0x1c, 0x00, 0x00)
                assertFalse(harness.session.isTransmitting)
            } finally {
                audio.releaseSend!!.countDown()
            }
            awaitUntil { harness.session.state.failureReason == "CIV timeout" }
            assertTrue(harness.factory.awaitAllClosed())
        }
    }

    @Test
    fun closedGuardBlocksRecoveryDiscoveryBeforeSocketTeardown() {
        SessionHarness(clock = TestClock()).use { harness ->
            harness.advanceToReceiving()
            harness.refresh(CONTROL, 1_101L)
            harness.watchdogTick(1_101L)
            val discovery = harness.tasks(watchdogTiming().discoveryPeriodMillis).single()
            val watchdog = harness.watchdogTask()
            harness.assertNoRecoveryDiscoveryDuringClose(discovery)
            assertTrue(discovery.isCancelled)
            assertTrue(watchdog.isCancelled)
            assertTrue(harness.factory.allChannels().none { it.isOpen })
            assertTrue(harness.tasks(watchdogTiming().initialReconnectMillis).isEmpty())
        }
    }

    @Test
    fun newSocketGenerationIgnoresCapturedTasksAndOldDatagrams() {
        val timing = watchdogTiming()
        SessionHarness(clock = TestClock(), config = testConfig(timing, autoReconnect = true)).use { harness ->
            val oldControl = harness.advanceToReceiving()
            val oldCiv = harness.factory.channel(CIV)
            harness.refresh(CONTROL, 1_101L)
            harness.watchdogTick(1_101L)
            val oldDiscovery = harness.tasks(timing.discoveryPeriodMillis).single()
            val oldWatchdog = harness.watchdogTask()
            // CONTROL eventually forces a session reconnect while CI-V recovery is still active.
            harness.watchdogTick(1_202L)
            harness.runTasks(harness.tasks(timing.initialReconnectMillis).single())
            assertFalse(oldControl.isOpen)
            assertTrue(harness.factory.channel(CONTROL).isOpen)
            harness.advanceToReceiving()
            assertEquals(emptyList<String>(), harness.watchdogTick(1_202L))
            harness.setTime(1_303L)
            val offset = harness.trace.size
            harness.runTasks(oldDiscovery, oldWatchdog)
            oldCiv.emitUnchecked(streamControlPacket(CIV, CIV_LOCAL_ID, Ic705ControlPacketCodec.TYPE_DISCONNECT))
            harness.drain()
            assertEquals(emptyList<String>(), harness.trace.drop(offset))
            assertEquals(Ic705RxSessionEngine.Phase.RECEIVING, harness.session.state.phase)
            assertEquals("phase:RECONNECT_WAIT:CONTROL timeout", harness.watchdogTick(1_303L).first())
        }
    }

    @Test
    fun oldDiscoveryTimeoutDoesNotStopReplacementDuringDiscovery() {
        val timing = watchdogTiming()
        SessionHarness(clock = TestClock(), config = testConfig(timing, autoReconnect = true)).use { harness ->
            harness.session.start()
            harness.drain()
            val oldTimeout = harness.tasks(timing.discoveryTimeoutMillis).single()

            harness.runTasks(oldTimeout)
            assertEquals(Ic705RxSessionEngine.Phase.RECONNECT_WAIT, harness.session.state.phase)
            harness.runTasks(harness.tasks(timing.initialReconnectMillis).single())
            val replacementTimeout = harness.tasks(timing.discoveryTimeoutMillis).single()
            assertTrue(oldTimeout.isCancelled)

            val offset = harness.trace.size
            harness.runTasks(oldTimeout)
            assertEquals(emptyList<String>(), harness.trace.drop(offset))
            assertEquals(Ic705RxSessionEngine.Phase.CONTROL_DISCOVERY, harness.session.state.phase)

            harness.runTasks(replacementTimeout)
            assertEquals(Ic705RxSessionEngine.Phase.RECONNECT_WAIT, harness.session.state.phase)
            assertEquals("CONTROL discovery timeout", harness.session.state.failureReason)
        }
    }

    @Test
    fun retiredAudioRuntimeCannotSendOrRetransmitThroughReplacementSocket() {
        val factory = FakeChannelFactory {}
        val channels = Ic705SessionChannels(
            testConfig(quietTiming()), factory, Ic705RxWireProfile.WFVIEW, { 1 }, { 1_000L }, Any(),
        )
        fun openChannels() = channels.open(onDatagram = { _, _ -> }, onError = {})
        openChannels()
        val oldAudio = channels.getValue(AUDIO)
        val oldSocket = factory.channel(AUDIO)
        val packet = Ic705ControlPacketCodec.encode(
            Ic705ControlPacket(Ic705ControlPacketCodec.TYPE_NULL, 0, oldAudio.localId, AUDIO_RADIO_ID),
        )
        try {
            oldAudio.remoteId = AUDIO_RADIO_ID
            assertTrue(oldAudio.sendTracked(packet))
            val oldSequence = Ic705ControlPacketCodec.decode(oldSocket.sentPackets.single()).sequence
            val request = Ic705ControlPacketCodec.encode(
                Ic705ControlPacket(
                    Ic705ControlPacketCodec.TYPE_RETRANSMIT, oldSequence, AUDIO_RADIO_ID, oldAudio.localId,
                ),
            )
            channels.close()
            openChannels()
            val newSocket = factory.channel(AUDIO)

            assertFalse(oldAudio.sendTracked(packet))
            oldAudio.retransmit(request)
            assertEquals(1, oldSocket.sentPackets.size)
            assertTrue(newSocket.sentPackets.isEmpty())
        } finally {
            channels.close()
        }
    }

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

    @Test
    fun defaultControlTimingMatchesSuccessfulRsBa1Cadence() {
        val timing = Ic705RxSessionTiming()
        assertEquals(100L, timing.pingPeriodMillis)
        assertEquals(100L, timing.idleCheckPeriodMillis)
        assertEquals(100L, timing.idleAfterMillis)
        assertEquals(3_000L, timing.connectionInfoSettleMillis)
        assertFalse(shouldSendIc705TrackedIdle(99L, 100L))
        assertTrue(shouldSendIc705TrackedIdle(100L, 100L))
    }

    @Test
    fun clientIdsMatchWfviewEndpointLayoutWithPortableFallback() {
        assertEquals(
            0x0117A029,
            ic705ClientIdForEndpoint(
                InetAddress.getByName("192.168.1.23"),
                41_001,
            ),
        )
        assertEquals(
            0x0001A029,
            ic705ClientIdForEndpoint(null, 41_001),
        )
        assertEquals(
            0x0001A029,
            ic705ClientIdForEndpoint(
                InetAddress.getByName("0.0.0.0"),
                41_001,
            ),
        )
    }

    @Test
    fun controlDiscoveryKeepsProfileSpecificReadyPingAndLoginOrder() {
        for (profile in Ic705RxWireProfile.values()) {
            SessionHarness(wireProfile = profile).use { harness ->
                harness.session.start()
                harness.drain()
                val control = harness.factory.channel(CONTROL)
                val localId = if (profile == Ic705RxWireProfile.WFVIEW) CONTROL_LOCAL_ID else RIGPLANE_CONTROL_LOCAL_ID
                val beforeDiscovery = control.sentPackets.size
                control.emit(
                    Ic705ControlPacketCodec.encode(
                        Ic705ControlPacket(Ic705ControlPacketCodec.TYPE_I_AM_HERE, 0, RADIO_ID, localId),
                    ),
                )
                harness.drain()

                val discoveredPackets = control.sentPackets.drop(beforeDiscovery)
                val ready = Ic705ControlPacketCodec.PACKET_SIZE
                val ping = Ic705HandshakeCodec.PING_PACKET_SIZE
                assertEquals(
                    profile.name,
                    if (profile == Ic705RxWireProfile.WFVIEW) listOf(ping, ready) else listOf(ready),
                    discoveredPackets.map { it.size },
                )
                assertEquals(Ic705ControlPacketCodec.TYPE_READY, Ic705ControlPacketCodec.decode(discoveredPackets.last()).type)

                val beforeReady = control.sentPackets.size
                control.emit(
                    Ic705ControlPacketCodec.encode(
                        Ic705ControlPacket(Ic705ControlPacketCodec.TYPE_READY, 1, RADIO_ID, localId),
                    ),
                )
                harness.drain()

                val login = Ic705HandshakeCodec.LOGIN_REQUEST_PACKET_SIZE
                assertEquals(
                    profile.name,
                    if (profile == Ic705RxWireProfile.WFVIEW) listOf(login) else listOf(ping, login),
                    control.sentPackets.drop(beforeReady).map { it.size },
                )
            }
        }
    }

    @Test
    fun rigplaneDiagnosticProfileUsesItsExactInitialControlEnvelope() {
        val harness = SessionHarness(wireProfile = Ic705RxWireProfile.RIGPLANE_DIAGNOSTIC)
        try {
            harness.session.start()
            harness.drain()
            val control = harness.factory.channel(Ic705ChannelRole.CONTROL)
            control.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_I_AM_HERE,
                        sequence = 0,
                        senderId = RADIO_ID,
                        receiverId = RIGPLANE_CONTROL_LOCAL_ID,
                    ),
                ),
            )
            harness.drain()
            control.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_I_AM_HERE,
                        sequence = 0,
                        senderId = RADIO_ID,
                        receiverId = RIGPLANE_CONTROL_LOCAL_ID,
                    ),
                ),
            )
            harness.drain()
            val ready = control.sentPackets.single {
                it.size == Ic705ControlPacketCodec.PACKET_SIZE &&
                    Ic705WireByteOrder.readUInt16Le(it, 0x04) == Ic705ControlPacketCodec.TYPE_READY
            }
            assertEquals(0, Ic705WireByteOrder.readUInt16Le(ready, 0x06))
            control.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_READY,
                        sequence = 1,
                        senderId = RADIO_ID,
                        receiverId = RIGPLANE_CONTROL_LOCAL_ID,
                    ),
                ),
            )
            harness.drain()

            val login = control.sentPackets.single {
                it.size == Ic705HandshakeCodec.LOGIN_REQUEST_PACKET_SIZE
            }
            assertEquals(0, Ic705WireByteOrder.readUInt16Le(login, 0x06))
            assertEquals(RIGPLANE_CONTROL_LOCAL_ID, Ic705WireByteOrder.readInt32Le(login, 0x08))
            assertEquals(0, Ic705WireByteOrder.readUInt16Be(login, 0x16))
            assertEquals(0, Ic705WireByteOrder.readUInt16Be(login, 0x1a))

            control.emit(
                loginAccepted(
                    senderId = RADIO_ID,
                    receiverId = RIGPLANE_CONTROL_LOCAL_ID,
                    tokenRequest = 0,
                    token = RADIO_TOKEN,
                ),
            )
            harness.drain()
            val tokenConfirm = control.sentPackets.single {
                it.size == Ic705HandshakeCodec.TOKEN_PACKET_SIZE &&
                    (it[0x15].toInt() and 0xff) == Ic705HandshakeCodec.TOKEN_REQUEST_CONFIRM
            }
            assertEquals(1, Ic705WireByteOrder.readUInt16Le(tokenConfirm, 0x06))
            assertEquals(0, Ic705WireByteOrder.readUInt16Be(tokenConfirm, 0x16))
        } finally {
            harness.close()
        }
    }

    @Test
    fun settledConnectionInfoAdvertisesRequiredWireCapabilitiesAndNeverWritesAudioOrPtt() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()

            assertEquals(50_001, harness.factory.requestedLocalAddress(Ic705ChannelRole.CONTROL).port)
            assertEquals(
                RADIO_CIV_PORT,
                harness.factory.requestedLocalAddress(Ic705ChannelRole.CIV).port,
            )
            assertEquals(
                RADIO_AUDIO_PORT,
                harness.factory.requestedLocalAddress(Ic705ChannelRole.AUDIO).port,
            )

            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = false,
                ),
            )
            harness.drain()
            assertTrue(control.sentPackets.none { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE })
            harness.awaitConnectionInfoCount(1)

            val request = control.sentPackets.single {
                it.size == Ic705ConnectionInfoCodec.PACKET_SIZE
            }
            assertEquals(Ic705HandshakeCodec.REQUEST_REPLY_REQUEST, request[0x14].toInt() and 0xff)
            assertEquals(CONNECTION_REQUEST_TYPE, request[0x15].toInt() and 0xff)
            assertEquals(1, request[0x70].toInt() and 0xff)
            assertEquals(1, request[0x71].toInt() and 0xff)
            assertFalse(harness.factory.allSentPackets().any(::looksLikeAudioPayload))
            assertTrue(harness.factory.channel(Ic705ChannelRole.CIV).sentPackets.isEmpty())
            assertTrue(harness.factory.channel(Ic705ChannelRole.AUDIO).sentPackets.isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test
    fun busyConnectionAnnouncementDoesNotAuthorizeOrAdvanceNegotiation() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()
            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = true,
                ),
            )
            harness.drain()

            assertEquals(Ic705RxSessionEngine.Phase.NEGOTIATING, harness.session.state.phase)
            assertFalse(harness.session.state.connectionRequestAuthorized)
            assertFalse(harness.session.state.connectionInfoReceived)
            assertTrue(control.sentPackets.none { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE })

            control.emit(
                tokenRenewalAuthorization(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    tokenRequest = RADIO_TOKEN_REQUEST,
                    token = RADIO_TOKEN,
                ),
            )
            harness.drain()
            assertTrue(control.sentPackets.none { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE })

            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = false,
                ),
            )
            harness.awaitConnectionInfoCount(1)

            val request = control.sentPackets.single {
                it.size == Ic705ConnectionInfoCodec.PACKET_SIZE
            }
            assertEquals(1, request[0x71].toInt() and 0xff)
        } finally {
            harness.close()
        }
    }

    @Test
    fun ownBusyAnnouncementAfterConninfoOpensDefaultStreamsWithoutStatusPacket() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()
            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = false,
                ),
            )
            harness.awaitConnectionInfoCount(1)

            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = true,
                    busyClientName = "APRSdroid",
                ),
            )
            harness.drain()

            assertEquals(Ic705RxSessionEngine.Phase.OPENING_STREAMS, harness.session.state.phase)
            assertEquals(
                InetSocketAddress(RADIO_ADDRESS.address, RADIO_CIV_PORT),
                harness.factory.channel(Ic705ChannelRole.CIV).remoteEndpoint,
            )
            assertEquals(
                InetSocketAddress(RADIO_ADDRESS.address, RADIO_AUDIO_PORT),
                harness.factory.channel(Ic705ChannelRole.AUDIO).remoteEndpoint,
            )
            assertTrue(harness.factory.channel(Ic705ChannelRole.CIV).sentPackets.isNotEmpty())
            assertTrue(harness.factory.channel(Ic705ChannelRole.AUDIO).sentPackets.isNotEmpty())
        } finally {
            harness.close()
        }
    }

    @Test
    fun realRadioZeroLengthPingIsAcceptedAndRepliedTo() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()
            val sentBefore = control.sentPackets.size
            val radioPing = Ic705HandshakeCodec.encodePing(
                Ic705PingPacket(
                    sequence = 7,
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    isReply = false,
                    timestampBits = 0x12345678,
                ),
            ).apply {
                fill(0, fromIndex = 0, toIndex = 4)
            }

            control.emit(radioPing)
            harness.drain()

            assertTrue(harness.issues.isEmpty())
            val reply = control.sentPackets.drop(sentBefore).single {
                it.size == Ic705HandshakeCodec.PING_PACKET_SIZE
            }
            assertEquals(Ic705HandshakeCodec.PING_PACKET_SIZE, Ic705WireByteOrder.readInt32Le(reply, 0))
            assertEquals(7, Ic705WireByteOrder.readUInt16Le(reply, 6))
            assertEquals(1, reply[0x10].toInt() and 0xff)
            assertTrue(reply.copyOfRange(0x11, 0x15).contentEquals(radioPing.copyOfRange(0x11, 0x15)))
        } finally {
            harness.close()
        }
    }

    @Test
    fun realRadioConnectionAnnouncementMarkerIsAccepted() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()
            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = false,
                ).apply {
                    // Observed on the real IC-705: the 0x90 announcement uses 0x03/0x00
                    // here, rather than the generic request/response markers.
                    this[0x14] = 0x03
                    this[0x15] = 0x00
                    Ic705WireByteOrder.writeUInt16Le(this, 0x04, 0)
                },
            )
            harness.drain()

            assertTrue(harness.issues.isEmpty())
            assertTrue(harness.session.state.connectionRequestAuthorized)
            assertTrue(harness.session.state.connectionInfoReceived)
            assertEquals(
                0,
                control.sentPackets.count { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE },
            )
            harness.awaitConnectionInfoCount(1)
            assertEquals(
                1,
                control.sentPackets.count { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun duplicateRealRadioConnectionAnnouncementsAreCoalescedBeforeStatus() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()
            val announcement = connectionAnnouncement(
                senderId = RADIO_ID,
                receiverId = CONTROL_LOCAL_ID,
                busy = false,
            ).apply {
                this[0x14] = 0x03
                this[0x15] = 0x00
                Ic705WireByteOrder.writeUInt16Le(this, 0x04, 0)
            }

            control.emit(announcement)
            control.emit(announcement)
            harness.drain()
            assertEquals(
                0,
                control.sentPackets.count { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE },
            )
            harness.awaitConnectionInfoCount(1)

            assertTrue(harness.issues.isEmpty())
            assertEquals(
                1,
                control.sentPackets.count { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE },
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun latestAnnouncementReplacesSettleAndAcceptedStatusCancelsRetry() {
        val timing = watchdogTiming().copy(connectionInfoRetryMillis = 31_007L)
        SessionHarness(clock = TestClock(), config = testConfig(timing)).use { harness ->
            val control = harness.advanceThroughTokenConfirmation()
            fun announcement(identityByte: Byte, name: String) = connectionAnnouncement(
                senderId = RADIO_ID,
                receiverId = CONTROL_LOCAL_ID,
                busy = false,
            ).apply {
                this[0x14] = 0x03
                this[0x15] = 0x00
                Ic705WireByteOrder.writeUInt16Le(this, 0x04, 0)
                fill(identityByte, fromIndex = 0x20, toIndex = 0x40)
                name.toByteArray(Charsets.US_ASCII).copyInto(this, destinationOffset = 0x40)
            }
            fun parameters() = control.sentPackets.filter {
                it.size == Ic705ConnectionInfoCodec.PACKET_SIZE &&
                    (it[0x14].toInt() and 0xff) == Ic705HandshakeCodec.REQUEST_REPLY_REQUEST &&
                    (it[0x15].toInt() and 0xff) == CONNECTION_REQUEST_TYPE
            }

            val first = announcement(0x11, "First")
            val latest = announcement(0x22, "Latest")
            control.emit(first)
            harness.drain()
            val firstSettle = harness.tasks(timing.connectionInfoSettleMillis).single()
            control.emit(latest)
            harness.drain()
            val latestSettle = harness.tasks(timing.connectionInfoSettleMillis).single()
            assertTrue("The first settle future must be cancelled", firstSettle.isCancelled)
            assertFalse(latestSettle.isCancelled)
            assertTrue(parameters().isEmpty())

            val settleTraceStart = harness.trace.size
            harness.runTasks(latestSettle)
            val request = parameters().single()
            assertArrayEquals(latest.copyOfRange(0x20, 0x40), request.copyOfRange(0x20, 0x40))
            assertArrayEquals(latest.copyOfRange(0x40, 0x60), request.copyOfRange(0x40, 0x60))
            val retry = harness.tasks(timing.connectionInfoRetryMillis).single()
            val settleTrace = harness.trace.drop(settleTraceStart)
            val sent = settleTrace.indexOf("send:CONTROL:size-${Ic705ConnectionInfoCodec.PACKET_SIZE}")
            val retryScheduled = settleTrace.indexOf("schedule:${timing.connectionInfoRetryMillis}")
            assertTrue(settleTrace.toString(), sent >= 0 && sent < retryScheduled)

            val statusTraceStart = harness.trace.size
            val civPort = 51_002
            val audioPort = 51_003
            control.emit(connectedStatus(RADIO_ID, CONTROL_LOCAL_ID, civPort, audioPort))
            harness.drain()
            assertTrue("Accepted status must cancel the retry future", retry.isCancelled)
            assertEquals(civPort, harness.factory.channel(CIV).remoteEndpoint?.port)
            assertEquals(audioPort, harness.factory.channel(AUDIO).remoteEndpoint?.port)
            val statusTrace = harness.trace.drop(statusTraceStart)
            val opening = statusTrace.indexOf("phase:OPENING_STREAMS:null")
            val cancelled = statusTrace.indexOf("cancel:${timing.connectionInfoRetryMillis}")
            val civDiscovery = statusTrace.indexOf(discoverySend(CIV))
            val audioDiscovery = statusTrace.indexOf(discoverySend(AUDIO))
            assertTrue(
                statusTrace.toString(),
                opening >= 0 && opening < cancelled && cancelled < civDiscovery && civDiscovery < audioDiscovery,
            )
            assertEquals(1, parameters().size)
        }
    }

    @Test
    fun controlRequestsUseUpdatedTokensAndRestartWithFreshWireState() {
        val timing = watchdogTiming().copy(tokenRenewalMillis = 31_008L)
        for (profile in Ic705RxWireProfile.entries) {
            SessionHarness(wireProfile = profile, clock = TestClock(), config = testConfig(timing)).use { harness ->
                val control = harness.advanceThroughTokenConfirmation()
                val login = control.sentPackets.single { it.size == Ic705HandshakeCodec.LOGIN_REQUEST_PACKET_SIZE }
                val localId = Ic705WireByteOrder.readInt32Le(login, 0x08)
                val expectedLoginSequence = if (profile == Ic705RxWireProfile.WFVIEW) 0x30 else 0
                val expectedLoginRequest = if (profile == Ic705RxWireProfile.WFVIEW) CLIENT_TOKEN_REQUEST else 0
                val confirmSequence = if (profile == Ic705RxWireProfile.WFVIEW) 0x31 else 0
                val confirmed = control.sentPackets.single {
                    it.size == Ic705HandshakeCodec.TOKEN_PACKET_SIZE &&
                        (it[0x15].toInt() and 0xff) == Ic705HandshakeCodec.TOKEN_REQUEST_CONFIRM
                }
                fun assertWireAuth(packet: ByteArray, sequence: Int, tokenRequest: Int, token: Int) {
                    assertEquals(sequence, Ic705WireByteOrder.readUInt16Be(packet, 0x16))
                    assertEquals(tokenRequest, Ic705WireByteOrder.readUInt16Be(packet, 0x1a))
                    assertEquals(token, Ic705WireByteOrder.readInt32Be(packet, 0x1c))
                }
                assertWireAuth(login, expectedLoginSequence, expectedLoginRequest, 0)
                assertWireAuth(confirmed, confirmSequence, expectedLoginRequest, RADIO_TOKEN)

                val renewedRequest = 0x6789
                val renewedToken = 0x13579bdf
                control.emit(tokenRenewalAuthorization(RADIO_ID, localId, renewedRequest, renewedToken))
                harness.drain()
                harness.runTasks(harness.tasks(timing.tokenRenewalMillis).single())
                val renewal = control.sentPackets.single {
                    it.size == Ic705HandshakeCodec.TOKEN_PACKET_SIZE &&
                        (it[0x15].toInt() and 0xff) == Ic705HandshakeCodec.TOKEN_REQUEST_RENEWAL
                }
                assertWireAuth(renewal, confirmSequence + 1, renewedRequest, renewedToken)

                control.emit(connectionAnnouncement(RADIO_ID, localId, busy = false))
                harness.awaitConnectionInfoCount(1)
                val parameters = control.sentPackets.single { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE }
                assertWireAuth(parameters, confirmSequence + 2, RADIO_TOKEN_REQUEST, RADIO_TOKEN)

                val closeTraceStart = harness.trace.size
                harness.session.stop()
                harness.drain()
                val delete = control.sentPackets.single {
                    it.size == Ic705HandshakeCodec.TOKEN_PACKET_SIZE &&
                        (it[0x15].toInt() and 0xff) == Ic705HandshakeCodec.TOKEN_REQUEST_DELETE
                }
                assertWireAuth(delete, confirmSequence + 3, RADIO_TOKEN_REQUEST, RADIO_TOKEN)
                val closeTrace = harness.trace.drop(closeTraceStart)
                val deleteSent = closeTrace.indexOf("send:CONTROL:size-${Ic705HandshakeCodec.TOKEN_PACKET_SIZE}")
                assertTrue(closeTrace.toString(), deleteSent >= 0 && deleteSent < closeTrace.indexOf("close:CONTROL"))

                val reopened = harness.advanceThroughTokenConfirmation()
                assertTrue(reopened !== control)
                val newLogin = reopened.sentPackets.single {
                    it.size == Ic705HandshakeCodec.LOGIN_REQUEST_PACKET_SIZE
                }
                assertWireAuth(newLogin, expectedLoginSequence, expectedLoginRequest, 0)
            }
        }
    }

    @Test
    fun explicitZeroPortStatusRemainsNegotiatingWithoutMalformedPacketIssue() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceThroughTokenConfirmation()
            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    busy = false,
                ),
            )
            harness.awaitConnectionInfoCount(1)

            control.emit(
                connectedStatus(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    civPort = 0,
                    audioPort = 0,
                ),
            )
            harness.drain()

            assertEquals(Ic705RxSessionEngine.Phase.NEGOTIATING, harness.session.state.phase)
            assertEquals("radio session not ready", harness.session.state.failureReason)
            assertTrue(harness.issues.isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test
    fun rejectedRenewalAfterFirstAudioClosesEveryChannelAndFailsWithoutReconnect() {
        val harness = SessionHarness()
        try {
            val control = harness.advanceToReceiving()
            val openedChannels = harness.factory.allChannels()
            assertEquals(Ic705RxSessionEngine.Phase.RECEIVING, harness.session.state.phase)
            assertEquals(3, openedChannels.size)
            assertTrue(openedChannels.all { it.isOpen })

            control.emit(
                tokenRenewalAuthorization(
                    senderId = RADIO_ID,
                    receiverId = CONTROL_LOCAL_ID,
                    tokenRequest = RADIO_TOKEN_REQUEST,
                    token = RADIO_TOKEN,
                ),
            )
            harness.drain()

            assertEquals(Ic705RxSessionEngine.Phase.FAILED, harness.session.state.phase)
            assertTrue(harness.session.state.failureReason?.contains("token") == true)
            assertTrue(openedChannels.none { it.isOpen })
        } finally {
            harness.close()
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

    private class SessionHarness(
        audioSink: PcmSink = NoOpPcmSink,
        private val wireProfile: Ic705RxWireProfile = Ic705RxWireProfile.WFVIEW,
        private val clock: TestClock? = null,
        config: Ic705RxSessionConfig = testConfig(if (clock == null) quietTiming() else watchdogTiming()),
        onAudioReset: (Ic705AudioReset) -> Unit = {},
        injectedControlExecutor: ScheduledThreadPoolExecutor? = null,
    ) : AutoCloseable {
        val trace = CopyOnWriteArrayList<String>()
        val factory = FakeChannelFactory(trace::add)
        val issues = CopyOnWriteArrayList<Ic705RxSessionIssue>()
        private val timing = config.timing
        private val scheduler = clock?.let { ManualScheduler(timing, trace::add) }
        private val controlExecutor = (injectedControlExecutor ?: scheduler ?: ScheduledThreadPoolExecutor(1)).apply {
            removeOnCancelPolicy = true
        }
        private val audioExecutor = ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(4),
        )
        private val randomValues = intArrayOf(
            CLIENT_TOKEN_REQUEST,
            CONTROL_LOCAL_ID,
            CIV_LOCAL_ID,
            AUDIO_LOCAL_ID,
        )
        private var randomIndex = 0

        val session = Ic705RxSession(
            config = config,
            audioSink = audioSink,
            callbacks = Ic705RxSessionCallbacks(
                onStateChanged = { trace += "phase:${it.phase}:${it.failureReason}" },
                onIssue = issues::add,
                onAudioReset = {
                    trace += "reset:${it.reason}"
                    onAudioReset(it)
                },
                onStreamRecovery = { trace += "recovery:${it.role}:${it.outcome}:${it.attempt}:${it.ageMillis}" },
            ),
            channelFactory = factory,
            controlExecutor = controlExecutor,
            audioExecutor = audioExecutor,
            randomInt = { randomValues[randomIndex++ % randomValues.size] },
            monotonicMillis = clock?.let { it::read } ?: { 1_000L },
            wireProfile = wireProfile,
        )

        fun advanceThroughTokenConfirmation(): FakeChannel {
            if (session.state.phase != Ic705RxSessionEngine.Phase.CONTROL_DISCOVERY) session.start()
            drain()
            val control = factory.channel(CONTROL)
            assertTrue(
                control.sentPackets.any {
                    it.size == Ic705ControlPacketCodec.PACKET_SIZE &&
                        Ic705WireByteOrder.readUInt16Le(it, 0x04) ==
                        Ic705ControlPacketCodec.TYPE_ARE_YOU_THERE
                },
            )
            control.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_I_AM_HERE,
                        sequence = 0,
                        senderId = RADIO_ID,
                        receiverId = localId(CONTROL),
                    ),
                ),
            )
            drain()
            control.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_READY,
                        sequence = 1,
                        senderId = RADIO_ID,
                        receiverId = localId(CONTROL),
                    ),
                ),
            )
            drain()
            assertTrue(
                control.sentPackets.any {
                    it.size == Ic705HandshakeCodec.LOGIN_REQUEST_PACKET_SIZE
                },
            )
            control.emit(
                loginAccepted(
                    senderId = RADIO_ID,
                    receiverId = localId(CONTROL),
                    tokenRequest = if (wireProfile.randomizeTokenRequest) CLIENT_TOKEN_REQUEST else 0,
                    token = RADIO_TOKEN,
                ),
            )
            drain()
            assertTrue(
                control.sentPackets.any {
                    it.size == Ic705HandshakeCodec.TOKEN_PACKET_SIZE &&
                        (it[0x15].toInt() and 0xff) ==
                        Ic705HandshakeCodec.TOKEN_REQUEST_CONFIRM
                },
            )
            return control
        }

        fun advanceToStreamsReady(): FakeChannel {
            val control = advanceThroughTokenConfirmation()
            control.emit(
                tokenRenewalAuthorization(
                    senderId = RADIO_ID,
                    receiverId = localId(CONTROL),
                    tokenRequest = RADIO_TOKEN_REQUEST,
                    token = RADIO_TOKEN,
                ),
            )
            drain()
            control.emit(
                connectionAnnouncement(
                    senderId = RADIO_ID,
                    receiverId = localId(CONTROL),
                    busy = false,
                ),
            )
            awaitConnectionInfoCount(1)
            control.emit(
                connectedStatus(
                    senderId = RADIO_ID,
                    receiverId = localId(CONTROL),
                    civPort = RADIO_CIV_PORT,
                    audioPort = RADIO_AUDIO_PORT,
                ),
            )
            drain()

            readyStream(
                channel = factory.channel(Ic705ChannelRole.CIV),
                localId = localId(CIV),
                radioId = CIV_RADIO_ID,
            )
            readyStream(
                channel = factory.channel(Ic705ChannelRole.AUDIO),
                localId = localId(AUDIO),
                radioId = AUDIO_RADIO_ID,
            )
            assertEquals(Ic705RxSessionEngine.Phase.STREAMS_READY, session.state.phase)
            return factory.channel(Ic705ChannelRole.AUDIO)
        }

        fun advanceToReceiving(): FakeChannel {
            val audio = advanceToStreamsReady()
            audio.emit(audioDatagram(audioSequence = 1, pcmSample = 0x1234, receiverId = localId(AUDIO)))
            flushAudio()
            drain()
            assertEquals(Ic705RxSessionEngine.Phase.RECEIVING, session.state.phase)
            return factory.channel(Ic705ChannelRole.CONTROL)
        }

        private fun readyStream(channel: FakeChannel, localId: Int, radioId: Int) {
            channel.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_I_AM_HERE,
                        sequence = 0,
                        senderId = radioId,
                        receiverId = localId,
                    ),
                ),
            )
            drain()
            channel.emit(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_READY,
                        sequence = 1,
                        senderId = radioId,
                        receiverId = localId,
                    ),
                ),
            )
            drain()
        }

        fun drain() {
            controlExecutor.submit {}.get(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

        fun localId(role: Ic705ChannelRole): Int = if (wireProfile.randomizeClientId) {
            when (role) {
                CONTROL -> CONTROL_LOCAL_ID
                CIV -> CIV_LOCAL_ID
                AUDIO -> AUDIO_LOCAL_ID
            }
        } else {
            ic705ClientIdForEndpoint(null, factory.channel(role).localPort)
        }

        fun refresh(role: Ic705ChannelRole, now: Long) {
            setTime(now)
            factory.channel(role).emit(Ic705HandshakeCodec.encodePing(
                Ic705PingPacket(0, radioId(role), localId(role), isReply = true, timestampBits = 0),
            ))
            drain()
        }

        fun discover(role: Ic705ChannelRole) {
            factory.channel(role).emit(streamControlPacket(role, localId(role), Ic705ControlPacketCodec.TYPE_I_AM_HERE))
            drain()
        }

        fun emitCiv(sequence: Int, vararg command: Int) {
            val frame = (listOf(0xfe, 0xfe, 0xe0, 0xa4) + command.toList() + 0xfd)
                .map(Int::toByte).toByteArray()
            factory.channel(CIV).emit(Ic705CivDatagramCodec.encode(Ic705CivDatagram(
                type = 0, sequence = sequence, senderId = CIV_RADIO_ID, receiverId = localId(CIV),
                civSequence = sequence, civFrame = frame,
            )))
            drain()
        }

        fun queueAudio(sequence: Int) {
            factory.channel(AUDIO).emit(audioDatagram(sequence, 0x1234, receiverId = localId(AUDIO)))
        }

        fun emitAudio(sequence: Int) {
            queueAudio(sequence)
            flushAudio()
            drain()
        }

        fun queuedAudioCount(): Int = audioExecutor.queue.size

        fun withAudioWorkerBlocked(block: () -> Unit) {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val worker = audioExecutor.submit {
                started.countDown()
                check(release.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            try {
                assertTrue(started.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                block()
            } finally {
                release.countDown()
                worker.get(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
            flushAudio()
        }

        fun assertNoRecoveryDiscoveryDuringClose(discovery: ManualTask) {
            val closed = CountDownLatch(1)
            val replayEvents = controlExecutor.submit<List<String>> {
                session.close { closed.countDown() }
                // close() has set the closed flag, but teardown is queued behind this callback.
                assertTrue(factory.allChannels().all { it.isOpen })
                assertFalse(discovery.isCancelled)
                val offset = trace.size
                discovery.command.run()
                trace.drop(offset)
            }.get(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            assertEquals(
                "Recovery discovery must be silent after close() marks the session closed",
                emptyList<String>(),
                replayEvents,
            )
            assertTrue(closed.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }

        fun clockReads(): Int = checkNotNull(clock).reads.get()

        fun setTime(now: Long) {
            checkNotNull(clock).now.set(now)
        }

        fun watchdogTask(): ManualTask = tasks(timing.watchdogPeriodMillis).single()

        fun tasks(delay: Long): List<ManualTask> = checkNotNull(scheduler).activeTasks(delay)

        fun runTasks(vararg tasks: ManualTask) {
            controlExecutor.submit { tasks.forEach { it.command.run() } }
                .get(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            drain()
        }

        fun watchdogTick(now: Long): List<String> {
            setTime(now)
            val traceStart = trace.size
            runTasks(watchdogTask())
            return trace.drop(traceStart)
        }

        fun awaitConnectionInfoCount(expectedCount: Int) {
            if (scheduler != null) {
                drain()
                scheduler.activeTasks(timing.connectionInfoSettleMillis).singleOrNull()?.let { runTasks(it) }
            }
            val control = factory.channel(Ic705ChannelRole.CONTROL)
            awaitUntil(TimeUnit.SECONDS.toMillis(BARRIER_TIMEOUT_SECONDS)) {
                drain()
                control.sentPackets.count { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE } == expectedCount
            }
            assertEquals(
                expectedCount,
                control.sentPackets.count { it.size == Ic705ConnectionInfoCodec.PACKET_SIZE },
            )
        }

        fun flushAudio() {
            audioExecutor.submit {}.get(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        }

        override fun close() {
            val closed = CountDownLatch(1)
            session.close { closed.countDown() }
            closed.await(5, TimeUnit.SECONDS)
            controlExecutor.shutdown()
            if (!controlExecutor.awaitTermination(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                controlExecutor.shutdownNow()
            }
            audioExecutor.shutdownNow()
        }
    }

    private class TestClock {
        val now = AtomicLong(1_000L)
        val reads = AtomicInteger()

        fun read(): Long {
            reads.incrementAndGet()
            return now.get()
        }
    }

    private class ManualTask(
        private val future: ScheduledFuture<Any?>,
        val command: Runnable,
        val delay: Long,
        private val record: (String) -> Unit,
    ) : ScheduledFuture<Any?> by future {
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean =
            future.cancel(mayInterruptIfRunning).also { if (it) record("cancel:$delay") }
    }

    private class DeferredExecuteScheduler : ScheduledThreadPoolExecutor(1) {
        private val testThread = Thread.currentThread()
        var deferNextExecute = false
        private var deferred: Runnable? = null

        override fun execute(command: Runnable) {
            if (Thread.currentThread() === testThread && deferNextExecute) {
                deferNextExecute = false
                check(deferred == null)
                deferred = command
            } else {
                super.execute(command)
            }
        }

        fun releaseDeferred() {
            val command = checkNotNull(deferred)
            deferred = null
            super.execute(command)
        }
    }

    /** Park the selected timers and run their original callbacks on the real control thread. */
    private class ManualScheduler(
        private val timing: Ic705RxSessionTiming,
        private val record: (String) -> Unit,
    ) : ScheduledThreadPoolExecutor(1) {
        private val captured = CopyOnWriteArrayList<ManualTask>()
        private val manualDelays = setOf(
            timing.discoveryTimeoutMillis,
            timing.connectionInfoSettleMillis,
            timing.connectionInfoRetryMillis,
            timing.initialReconnectMillis,
            Ic705PttStateMachine.DEFAULT_ACK_TIMEOUT_MS,
            Ic705PttStateMachine.DEFAULT_WATCHDOG_MS,
        )

        fun activeTasks(delay: Long): List<ManualTask> =
            captured.filter { it.delay == delay && !it.isCancelled }

        override fun scheduleWithFixedDelay(
            command: Runnable,
            initialDelay: Long,
            delay: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> = capture(command, unit.toMillis(delay))

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            val millis = unit.toMillis(delay)
            return if (millis in manualDelays) capture(command, millis)
            else super.schedule(command, delay, unit)
        }

        private fun capture(command: Runnable, delay: Long): ManualTask {
            val future = super.schedule(Callable<Any?> { command.run(); null }, Long.MAX_VALUE, TimeUnit.NANOSECONDS)
            return ManualTask(future, command, delay, record).also {
                captured += it
                record("schedule:$delay")
            }
        }
    }

    private class FakeChannelFactory(private val record: (String) -> Unit) : Ic705DatagramChannelFactory {
        private val channels = ConcurrentHashMap<Ic705ChannelRole, FakeChannel>()
        private val requestedLocalAddresses =
            ConcurrentHashMap<Ic705ChannelRole, InetSocketAddress>()

        override fun create(
            role: Ic705ChannelRole,
            localAddress: InetSocketAddress,
            onDatagram: (Ic705ReceivedDatagram) -> Unit,
            onError: (IOException) -> Unit,
        ): Ic705DatagramChannel = FakeChannel(
            role = role,
            onDatagram = onDatagram,
            record = record,
            localPort = when (role) {
                Ic705ChannelRole.CONTROL -> 41_001
                Ic705ChannelRole.CIV -> 41_002
                Ic705ChannelRole.AUDIO -> 41_003
            },
        ).also {
            requestedLocalAddresses[role] = localAddress
            channels[role] = it
        }

        fun channel(role: Ic705ChannelRole): FakeChannel =
            checkNotNull(channels[role]) { "$role channel was not created" }

        fun requestedLocalAddress(role: Ic705ChannelRole): InetSocketAddress =
            checkNotNull(requestedLocalAddresses[role]) { "$role channel was not requested" }

        fun allSentPackets(): List<ByteArray> = channels.values.flatMap { channel ->
            channel.sentPackets.map(ByteArray::copyOf)
        }

        fun allChannels(): List<FakeChannel> = channels.values.toList()

        fun awaitAllClosed(): Boolean {
            try {
                awaitUntil(TimeUnit.SECONDS.toMillis(BARRIER_TIMEOUT_SECONDS)) {
                    channels.values.none { it.isOpen }
                }
            } catch (_: Throwable) {}
            return channels.values.none { it.isOpen }
        }
    }

    private class FakeChannel(
        override val role: Ic705ChannelRole,
        private val onDatagram: (Ic705ReceivedDatagram) -> Unit,
        override val localPort: Int,
        private val record: (String) -> Unit,
    ) : Ic705DatagramChannel {
        var sendStarted: CountDownLatch? = null
            private set
        var releaseSend: CountDownLatch? = null
            private set

        fun installSendBlock() {
            sendStarted = CountDownLatch(1)
            releaseSend = CountDownLatch(1)
        }

        override val boundLocalAddress: InetAddress = InetAddress.getByName("192.168.1.23")
        val sentPackets = CopyOnWriteArrayList<ByteArray>()
        val pttOffSent = CountDownLatch(1)

        @Volatile
        override var isOpen: Boolean = false
            private set

        @Volatile
        override var remoteEndpoint: InetSocketAddress? = null
            private set

        override fun open() {
            isOpen = true
        }

        override fun setRemoteEndpoint(endpoint: InetSocketAddress?, lockSource: Boolean) {
            remoteEndpoint = endpoint
        }

        override fun send(data: ByteArray) {
            check(isOpen)
            val started = sendStarted
            val released = releaseSend
            if (started != null && released != null && data.size > Ic705CivDatagramCodec.HEADER_SIZE) {
                started.countDown()
                check(released.await(BARRIER_TIMEOUT_SECONDS, TimeUnit.SECONDS))
            }
            sentPackets += data.copyOf()
            val type = when (data.size) {
                Ic705HandshakeCodec.PING_PACKET_SIZE -> "ping"
                Ic705ControlPacketCodec.PACKET_SIZE -> Ic705WireByteOrder.readUInt16Le(data, 0x04).toString()
                else -> if (looksLikeAudioPayload(data)) "audio" else "size-${data.size}"
            }
            record("send:$role:$type")
            if (role == CIV && data.size == Ic705CivDatagramCodec.HEADER_SIZE + 8 && data.takeLast(4) == pttOffSuffix) {
                pttOffSent.countDown()
            }
        }

        fun emit(data: ByteArray) {
            check(isOpen)
            emitUnchecked(data)
        }

        fun emitUnchecked(data: ByteArray) {
            onDatagram(
                Ic705ReceivedDatagram(
                    data = data.copyOf(),
                    source = RADIO_ADDRESS,
                ),
            )
        }

        override fun close() {
            record("close:$role")
            isOpen = false
        }
    }

    private object NoOpPcmSink : PcmSink {
        override val format = PcmFormat(
            sampleRateHz = Ic705AudioPacketCodec.SAMPLE_RATE_HZ,
            channelCount = 1,
            encoding = PcmEncoding.PCM_16_LE,
        )

        override fun write(buffer: ShortArray, offset: Int, length: Int) = Unit
        override fun close() = Unit
    }

    private class CountingPcmSink : PcmSink {
        override val format = NoOpPcmSink.format
        val writeCount = AtomicInteger()

        override fun write(buffer: ShortArray, offset: Int, length: Int) {
            writeCount.addAndGet(length)
        }

        override fun close() = Unit
    }

    private class BlockingPcmSink(private val blockOnWrite: Int = 1) : PcmSink {
        override val format = NoOpPcmSink.format
        val writeStarted = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val writeCount = AtomicInteger()

        override fun write(buffer: ShortArray, offset: Int, length: Int) {
            if (writeCount.incrementAndGet() != blockOnWrite) return
            writeStarted.countDown()
            var released = false
            while (!released) {
                try {
                    releaseWrite.await()
                    released = true
                } catch (_: InterruptedException) {
                    // close() interrupts the audio executor, but its completion callback
                    // must still wait until the sink has actually released this write.
                }
            }
        }

        override fun close() = Unit
    }

    private companion object {
        const val CONNECTION_REQUEST_TYPE = 0x03
        const val CLIENT_TOKEN_REQUEST = 0x1234
        const val RADIO_TOKEN_REQUEST = 0x4567
        const val RADIO_TOKEN = 0x23456789
        const val CONTROL_LOCAL_ID = 0x0117A029
        const val RIGPLANE_CONTROL_LOCAL_ID = 0x0001A029
        const val CIV_LOCAL_ID = 0x0117A02A
        const val AUDIO_LOCAL_ID = 0x0117A02B
        const val RADIO_ID = 0x33445566
        const val CIV_RADIO_ID = 0x44556677
        const val AUDIO_RADIO_ID = 0x55667711
        const val RADIO_CIV_PORT = 50_002
        const val RADIO_AUDIO_PORT = 50_003
        const val BARRIER_TIMEOUT_SECONDS = 2L

        val RADIO_ADDRESS = InetSocketAddress(InetAddress.getByName("192.0.2.1"), 50_001)

        val pttOffSuffix = listOf<Byte>(0x1c, 0x00, 0x00, 0xfd.toByte())
        val pttQuerySuffix = listOf<Byte>(0x1c, 0x00, 0xfd.toByte())

        fun testTxPacket() = Parser.parseAX25(
            Packet("APRS", "N0CALL", emptyArray(), Packet.AX25_CONTROL_APRS,
                Packet.AX25_PROTOCOL_NO_LAYER_3, "!4903.50N/07201.75W-Test".toByteArray(),
            ).bytesWithoutCRC(),
        )

        fun testConfig(timing: Ic705RxSessionTiming, autoReconnect: Boolean = false) = Ic705RxSessionConfig(
            radioAddress = RADIO_ADDRESS.address,
            controlPort = RADIO_ADDRESS.port,
            username = "N0CALL",
            password = "test-password",
            autoReconnect = autoReconnect,
            timing = timing,
        )

        fun discoverySend(role: Ic705ChannelRole): String =
            "send:$role:${Ic705ControlPacketCodec.TYPE_ARE_YOU_THERE}"

        fun List<String>.recoveries(): List<String> = filter { it.startsWith("recovery:") }

        fun radioId(role: Ic705ChannelRole): Int = when (role) {
            CONTROL -> RADIO_ID
            CIV -> CIV_RADIO_ID
            AUDIO -> AUDIO_RADIO_ID
        }

        fun streamControlPacket(role: Ic705ChannelRole, localId: Int, type: Int): ByteArray =
            Ic705ControlPacketCodec.encode(Ic705ControlPacket(type, 0, radioId(role), localId))

        fun quietTiming() = Ic705RxSessionTiming(
            discoveryPeriodMillis = 30_000L,
            discoveryTimeoutMillis = 30_000L,
            pingPeriodMillis = 30_000L,
            idleCheckPeriodMillis = 30_000L,
            idleAfterMillis = 30_000L,
            tokenRenewalMillis = 30_000L,
            watchdogPeriodMillis = 30_000L,
            channelTimeoutMillis = 30_000L,
            handshakeStageTimeoutMillis = 30_000L,
            negotiationTimeoutMillis = 30_000L,
            connectionInfoSettleMillis = 100L,
            connectionInfoRetryMillis = 30_000L,
            initialReconnectMillis = 30_000L,
            maximumReconnectMillis = 30_000L,
        )

        fun watchdogTiming() = quietTiming().copy(
            discoveryPeriodMillis = 31_001L,
            discoveryTimeoutMillis = 31_002L,
            pingPeriodMillis = 31_003L,
            idleCheckPeriodMillis = 31_004L,
            watchdogPeriodMillis = 31_005L,
            initialReconnectMillis = 31_006L,
            maximumReconnectMillis = 31_006L,
            channelTimeoutMillis = 100L,
            civChannelTimeoutMillis = 100L,
            audioChannelTimeoutMillis = 100L,
            audioPostTxGraceMillis = 30L,
            streamRecoveryResponseMillis = 20L,
        )

        fun loginAccepted(
            senderId: Int,
            receiverId: Int,
            tokenRequest: Int,
            token: Int,
        ): ByteArray = authenticatedPacket(
            size = Ic705HandshakeCodec.LOGIN_RESPONSE_PACKET_SIZE,
            senderId = senderId,
            receiverId = receiverId,
            requestType = 0,
            tokenRequest = tokenRequest,
            token = token,
        )

        fun tokenRenewalAuthorization(
            senderId: Int,
            receiverId: Int,
            tokenRequest: Int,
            token: Int,
        ): ByteArray = authenticatedPacket(
            size = Ic705HandshakeCodec.TOKEN_PACKET_SIZE,
            senderId = senderId,
            receiverId = receiverId,
            requestType = Ic705HandshakeCodec.TOKEN_REQUEST_RENEWAL,
            tokenRequest = tokenRequest,
            token = token,
        ).apply {
            Ic705WireByteOrder.writeInt32Be(this, 0x30, -1)
        }

        fun connectionAnnouncement(
            senderId: Int,
            receiverId: Int,
            busy: Boolean,
            busyClientName: String? = null,
        ): ByteArray = authenticatedPacket(
            size = Ic705ConnectionInfoCodec.PACKET_SIZE,
            senderId = senderId,
            receiverId = receiverId,
            requestType = CONNECTION_REQUEST_TYPE,
            tokenRequest = RADIO_TOKEN_REQUEST,
            token = RADIO_TOKEN,
        ).apply {
            this[0x60] = if (busy) 1 else 0
            if (busyClientName != null) {
                busyClientName.toByteArray().copyInto(this, destinationOffset = 0x64)
            }
        }

        fun connectedStatus(
            senderId: Int,
            receiverId: Int,
            civPort: Int,
            audioPort: Int,
        ): ByteArray = authenticatedPacket(
            size = Ic705HandshakeCodec.STATUS_PACKET_SIZE,
            senderId = senderId,
            receiverId = receiverId,
            requestType = 0,
            tokenRequest = RADIO_TOKEN_REQUEST,
            token = RADIO_TOKEN,
        ).apply {
            Ic705WireByteOrder.writeInt32Be(this, 0x30, 0)
            this[0x40] = 0
            Ic705WireByteOrder.writeUInt16Be(this, 0x42, civPort)
            Ic705WireByteOrder.writeUInt16Be(this, 0x46, audioPort)
        }

        fun audioDatagram(audioSequence: Int, pcmSample: Int, receiverId: Int = AUDIO_LOCAL_ID): ByteArray =
            Ic705AudioPacketCodec.encode(
                sequence = audioSequence,
                senderId = AUDIO_RADIO_ID,
                receiverId = receiverId,
                audioSequence = audioSequence,
                pcmPayload = byteArrayOf(
                    (pcmSample and 0xff).toByte(),
                    ((pcmSample ushr 8) and 0xff).toByte(),
                ),
            )

        fun authenticatedPacket(
            size: Int,
            senderId: Int,
            receiverId: Int,
            requestType: Int,
            tokenRequest: Int,
            token: Int,
        ): ByteArray = ByteArray(size).apply {
            Ic705WireByteOrder.writeInt32Le(this, 0x00, size)
            Ic705WireByteOrder.writeUInt16Le(this, 0x04, Ic705HandshakeCodec.RESPONSE_TYPE)
            Ic705WireByteOrder.writeUInt16Le(this, 0x06, 1)
            Ic705WireByteOrder.writeInt32Le(this, 0x08, senderId)
            Ic705WireByteOrder.writeInt32Le(this, 0x0c, receiverId)
            Ic705WireByteOrder.writeUInt16Be(
                this,
                0x12,
                size - Ic705ControlPacketCodec.PACKET_SIZE,
            )
            this[0x14] = Ic705HandshakeCodec.REQUEST_REPLY_RESPONSE.toByte()
            this[0x15] = requestType.toByte()
            Ic705WireByteOrder.writeUInt16Be(this, 0x16, 1)
            Ic705WireByteOrder.writeUInt16Be(this, 0x1a, tokenRequest)
            Ic705WireByteOrder.writeInt32Be(this, 0x1c, token)
        }

        fun looksLikeAudioPayload(data: ByteArray): Boolean =
            data.size > Ic705AudioPacketCodec.HEADER_SIZE &&
                runCatching {
                    Ic705WireByteOrder.readInt32Le(data, 0x00) == data.size &&
                        Ic705WireByteOrder.readUInt16Be(data, 0x16) ==
                        data.size - Ic705AudioPacketCodec.HEADER_SIZE
                }.getOrDefault(false)
    }
}
