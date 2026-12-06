// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.util.concurrent.TimeUnit
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacket
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.AUDIO
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.CIV
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole.CONTROL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import org.aprsdroid.app.awaitUntil
import org.junit.Test

class Ic705RxSessionRecoveryTest {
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
}
