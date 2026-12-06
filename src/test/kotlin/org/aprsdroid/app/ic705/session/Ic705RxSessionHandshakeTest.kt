// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.net.InetAddress
import java.net.InetSocketAddress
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Ic705RxSessionHandshakeTest {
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
}
