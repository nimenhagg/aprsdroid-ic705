// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.io.IOException
import java.net.InetSocketAddress
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec
import org.aprsdroid.app.ic705.protocol.Ic705HandshakeCodec
import org.aprsdroid.app.ic705.protocol.Ic705ProtocolException
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705ReceivedDatagram

/** Handles datagrams admitted to the control executor by the session. */
internal class Ic705SessionDatagrams(
    private val channelLifecycle: Ic705SessionChannelLifecycle,
    private val controlHandshake: Ic705ControlHandshake,
    private val monotonicMillis: () -> Long,
    private val onCivFrame: (ByteArray) -> Unit,
    private val onRecoverableFailure: (String) -> Unit,
    private val reportIssue: (Ic705RxSessionIssueCode, Ic705ChannelRole, Ic705PacketDiagnostic?) -> Unit,
) {
    fun receive(runtime: Ic705SessionChannels.Runtime, datagram: Ic705ReceivedDatagram) {
        val role = runtime.role
        try {
            if (datagram.data.size == Ic705HandshakeCodec.PING_PACKET_SIZE) {
                // Real radios use a zero declared-length field for ping packets,
                // so they must be decoded before the generic envelope validator.
                runtime.receivePing(datagram.data)
                runtime.lastReceivedAtMillis.set(monotonicMillis())
                return
            }
            validateIc705CommonEnvelope(datagram.data, runtime.localId)
            runtime.lastReceivedAtMillis.set(monotonicMillis())
            when {
                datagram.data.size == Ic705ControlPacketCodec.PACKET_SIZE -> {
                    handleControlPacket(runtime, datagram.data, datagram.source)
                }
                role == Ic705ChannelRole.CONTROL &&
                    datagram.data.size in IC705_AUTHENTICATED_PACKET_SIZES -> {
                    controlHandshake.receive(datagram.data, runtime.localId) { runtime.remoteId = it }
                }
                isIc705VariableRetransmit(datagram.data) -> runtime.retransmit(datagram.data)
                role == Ic705ChannelRole.CIV &&
                    datagram.data.size > Ic705CivDatagramCodec.HEADER_SIZE &&
                    (datagram.data[0x10].toInt() and 0xff) == Ic705CivDatagramCodec.CIV_MARKER -> {
                    val packet = Ic705CivDatagramCodec.decode(datagram.data, expectedReceiverId = runtime.localId)
                    onCivFrame(packet.civFrame)
                }
                else -> Unit
            }
        } catch (_: IOException) {
            reportIssue(Ic705RxSessionIssueCode.SOCKET_IO, role, null)
            onRecoverableFailure("$role socket I/O")
        } catch (_: Ic705ProtocolException) {
            reportIssue(
                Ic705RxSessionIssueCode.MALFORMED_PACKET,
                role,
                ic705PacketDiagnostic(datagram.data, runtime.localId),
            )
        } catch (_: IllegalArgumentException) {
            reportIssue(
                Ic705RxSessionIssueCode.MALFORMED_PACKET,
                role,
                ic705PacketDiagnostic(datagram.data, runtime.localId),
            )
        }
    }

    private fun handleControlPacket(
        runtime: Ic705SessionChannels.Runtime,
        data: ByteArray,
        source: InetSocketAddress,
    ) {
        val packet = Ic705ControlPacketCodec.decode(data, expectedReceiverId = runtime.localId)
        when (packet.type) {
            Ic705ControlPacketCodec.TYPE_RETRANSMIT -> runtime.retransmit(data)
            Ic705ControlPacketCodec.TYPE_ARE_YOU_THERE -> runtime.replyToDiscovery(packet)
            Ic705ControlPacketCodec.TYPE_I_AM_HERE -> {
                channelLifecycle.onChannelDiscovered(runtime, packet.senderId, source)
            }
            Ic705ControlPacketCodec.TYPE_READY -> channelLifecycle.onChannelReady(runtime)
            Ic705ControlPacketCodec.TYPE_DISCONNECT -> {
                onRecoverableFailure("radio disconnected")
            }
        }
    }
}
