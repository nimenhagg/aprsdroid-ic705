// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import android.util.Log
import java.io.IOException
import java.net.InetSocketAddress
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicLong
import org.aprsdroid.app.ic705.protocol.Ic705CivChannelAction
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagram
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import org.aprsdroid.app.ic705.protocol.Ic705CivOpenClosePacket
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacket
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec
import org.aprsdroid.app.ic705.protocol.Ic705HandshakeCodec
import org.aprsdroid.app.ic705.protocol.Ic705PingPacket
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705DatagramChannel
import org.aprsdroid.app.ic705.transport.Ic705DatagramChannelFactory
import org.aprsdroid.app.ic705.transport.Ic705ReceivedDatagram

/** Owns the UDP runtimes of one active connection and the TX sequence snapshot. */
internal class Ic705SessionChannels(
    private val config: Ic705RxSessionConfig,
    private val factory: Ic705DatagramChannelFactory,
    private val profile: Ic705RxWireProfile,
    private val randomInt: () -> Int,
    private val monotonicMillis: () -> Long,
    private val snapshotLock: Any,
) {
    private val byRole = java.util.Collections.synchronizedMap(
        EnumMap<Ic705ChannelRole, Runtime>(Ic705ChannelRole::class.java),
    )

    @Volatile
    var snapshot = Ic705ChannelSnapshot()
        private set

    /** Called by the control executor, which also owns open and close. */
    val runtimes: Collection<Runtime>
        get() = byRole.values

    operator fun get(role: Ic705ChannelRole): Runtime? = byRole[role]

    fun getValue(role: Ic705ChannelRole): Runtime =
        this[role] ?: throw IOException("$role runtime is unavailable")

    fun commitTxSequences(outerSequence: Int, audioSequence: Int) {
        synchronized(snapshotLock) {
            snapshot = snapshot.withTxSequences(outerSequence, audioSequence)
        }
    }

    fun open(
        onDatagram: (Runtime, Ic705ReceivedDatagram) -> Unit,
        onError: (Ic705ChannelRole) -> Unit,
    ) {
        synchronized(snapshotLock) { snapshot = snapshot.resetChannels() }
        val now = monotonicMillis()
        for (role in Ic705ChannelRole.values()) {
            byRole[role] = Runtime(role, now, onDatagram, onError)
        }
        getValue(Ic705ChannelRole.CONTROL).channel.setRemoteEndpoint(
            InetSocketAddress(config.radioAddress, config.controlPort),
            lockSource = false,
        )
        runtimes.forEach { it.channel.open() }
        runtimes.forEach { runtime ->
            val localId = if (profile.randomizeClientId) {
                // RS-BA1 uses independent IDs even with fixed ports.
                randomInt().takeUnless { it == 0 } ?: 1
            } else {
                ic705ClientIdForEndpoint(null, runtime.channel.localPort)
            }
            runtime.updateIds { it.copy(localId = localId) }
        }
    }

    fun close() {
        runtimes.forEach(Runtime::retire)
        runtimes.forEach { runtime -> runCatching(runtime.channel::close) }
        byRole.clear()
    }

    private fun preferredLocalAddress(role: Ic705ChannelRole): InetSocketAddress {
        val port = when (role) {
            Ic705ChannelRole.CONTROL -> config.controlPort
            Ic705ChannelRole.CIV -> config.controlPort + 1
            Ic705ChannelRole.AUDIO -> config.controlPort + 2
        }
        // RS-BA1 uses symmetric local and remote port numbers.
        return InetSocketAddress(if (port in 1..0xffff) port else 0)
    }

    internal inner class Runtime(
        val role: Ic705ChannelRole,
        now: Long,
        onDatagram: (Runtime, Ic705ReceivedDatagram) -> Unit,
        onError: (Ic705ChannelRole) -> Unit,
    ) {
        val channel = factory.create(
            role,
            preferredLocalAddress(role),
            { datagram -> onDatagram(this, datagram) },
            { onError(role) },
        )
        private val trackedPackets = Ic705TrackedPacketStore(
            initialSequence = profile.initialTrackedSequence,
            monotonicMillis = monotonicMillis,
        )
        val lastReceivedAtMillis = AtomicLong(now)
        private var pingSequence = 0

        @Volatile
        private var ids = Ic705ChannelIds(localId = 0)
        private val sendLock = Any()
        private var retired = false

        val localId: Int
            get() = ids.localId

        var remoteId: Int?
            get() = ids.remoteId
            set(value) = updateIds { it.copy(remoteId = value) }

        fun updateIds(update: (Ic705ChannelIds) -> Ic705ChannelIds) {
            synchronized(snapshotLock) {
                ids = update(ids)
                snapshot = snapshot.withChannelIds(role, ids)
            }
        }

        private fun nextCivSequence(): Int = synchronized(snapshotLock) {
            val sequence = ids.civSequence
            updateIds { it.copy(civSequence = (sequence + 1) and 0xffff) }
            sequence
        }

        fun sendCivFrame(frame: ByteArray) {
            val remote = checkNotNull(remoteId) { "CI-V remote endpoint is unavailable" }
            val sent = sendTracked(
                Ic705CivDatagramCodec.encode(
                    Ic705CivDatagram(
                        type = 0,
                        sequence = 0,
                        senderId = localId,
                        receiverId = remote,
                        civSequence = nextCivSequence(),
                        civFrame = frame,
                    ),
                ),
            )
            if (!sent) throw IOException("CI-V UDP channel has been retired")
        }

        fun civOpenClosePacket(action: Ic705CivChannelAction): ByteArray =
            Ic705HandshakeCodec.encodeCivOpenClose(
                Ic705CivOpenClosePacket(
                    sequence = 0,
                    senderId = localId,
                    receiverId = requireNotNull(remoteId),
                    civSequence = nextCivSequence(),
                    action = action,
                ),
            )

        fun controlPacket(type: Int, sequence: Int = 0): ByteArray =
            Ic705ControlPacketCodec.encode(Ic705ControlPacket(type, sequence, localId, requireNotNull(remoteId)))

        fun sendDiscoveryProbe() {
            sendUntracked(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(Ic705ControlPacketCodec.TYPE_ARE_YOU_THERE, 0, localId, 0),
                ),
            )
        }

        fun replyToDiscovery(packet: Ic705ControlPacket) {
            sendUntracked(
                Ic705ControlPacketCodec.encode(
                    Ic705ControlPacket(
                        type = Ic705ControlPacketCodec.TYPE_I_AM_HERE,
                        sequence = packet.sequence,
                        senderId = localId,
                        receiverId = packet.senderId,
                    ),
                ),
            )
        }

        fun receivePing(data: ByteArray) {
            val packet = Ic705HandshakeCodec.decodePing(data, expectedReceiverId = localId)
            if (packet.isReply) {
                if (packet.sequence == pingSequence) pingSequence = (pingSequence + 1) and 0xffff
            } else {
                sendUntracked(
                    Ic705HandshakeCodec.encodePing(
                        packet.copy(senderId = localId, receiverId = packet.senderId, isReply = true),
                    ),
                )
            }
        }

        fun sendPing() {
            val remote = remoteId ?: return
            sendUntracked(
                Ic705HandshakeCodec.encodePing(
                    Ic705PingPacket(
                        sequence = pingSequence,
                        senderId = localId,
                        receiverId = remote,
                        isReply = false,
                        timestampBits = System.currentTimeMillis().toInt(),
                    ),
                ),
            )
        }

        fun sendIdleIfDue() {
            if (shouldSendIc705TrackedIdle(trackedPackets.millisSinceLastTracked(), config.timing.idleAfterMillis)) {
                sendTracked(controlPacket(Ic705ControlPacketCodec.TYPE_NULL))
            }
        }

        fun retire() {
            synchronized(sendLock) { retired = true }
        }

        @Throws(IOException::class)
        fun sendTracked(template: ByteArray, canSend: () -> Boolean = { true }): Boolean =
            synchronized(sendLock) {
                if (retired || !canSend()) return false
                if (!channel.isOpen) throw IOException("$role UDP channel is not open")
                val tracked = trackedPackets.track(template)
                try {
                    channel.send(tracked.data)
                } catch (error: Exception) {
                    trackedPackets.discard(tracked.sequence)
                    if (error is IOException) throw error
                    throw IOException("$role UDP send failed", error)
                }
                true
            }

        fun sendUntracked(data: ByteArray) {
            synchronized(sendLock) {
                if (retired) return
                if (!channel.isOpen) {
                    Log.w(TAG, "sendUntracked($role): channel is not open")
                    return
                }
                try {
                    channel.send(data)
                } catch (error: Exception) {
                    Log.w(TAG, "sendUntracked($role) failed: ${error.message}")
                }
            }
        }

        fun retransmit(data: ByteArray) {
            val endpointIds = ids
            Ic705ControlPacketCodec.decodeRetransmitRequest(data, endpointIds.localId).forEach { sequence ->
                // Wait for a concurrent tracked send to either succeed or roll back.
                synchronized(sendLock) {
                    val stored = trackedPackets.find(sequence)
                    if (stored != null) {
                        sendUntracked(stored)
                    } else if (profile.replyToUnknownRetransmit) {
                        sendUntracked(
                            Ic705ControlPacketCodec.encode(
                                Ic705ControlPacket(
                                    type = Ic705ControlPacketCodec.TYPE_NULL,
                                    sequence = sequence,
                                    senderId = endpointIds.localId,
                                    receiverId = requireNotNull(endpointIds.remoteId),
                                ),
                            ),
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "Ic705RxSession"
    }
}
