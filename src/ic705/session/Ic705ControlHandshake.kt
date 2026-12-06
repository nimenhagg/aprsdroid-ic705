// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import org.aprsdroid.app.ic705.protocol.Ic705ConnectionInfoCodec
import org.aprsdroid.app.ic705.protocol.Ic705ConnectionParameters
import org.aprsdroid.app.ic705.protocol.Ic705HandshakeCodec

/** CONTROL authentication and stream negotiation, confined to the control executor. */
internal class Ic705ControlHandshake(
    private val config: Ic705RxSessionConfig,
    profile: Ic705RxWireProfile,
    private val state: () -> Ic705RxSessionEngine.State,
    private val dispatch: (Ic705RxSessionEngine.Event) -> Unit,
) {
    private val controlWire = Ic705ControlWireState(profile)

    fun reset(initialTokenRequest: Int = 0) = controlWire.reset(initialTokenRequest)

    fun receive(data: ByteArray, localId: Int, updateRemoteId: (Int) -> Unit) {
        when (data.size) {
            Ic705HandshakeCodec.LOGIN_RESPONSE_PACKET_SIZE -> {
                val response = Ic705HandshakeCodec.decodeLoginResponse(data, localId)
                if (response.isAuthenticated) {
                    controlWire.updateRadioToken(response.header.token)
                    dispatch(Ic705RxSessionEngine.Event.LoginAccepted(response.header.token))
                } else {
                    dispatch(Ic705RxSessionEngine.Event.LoginRejected("authentication rejected"))
                }
            }
            Ic705HandshakeCodec.TOKEN_PACKET_SIZE -> {
                val tokenPacket = Ic705HandshakeCodec.decodeTokenPacket(data, localId)
                if (
                    tokenPacket.header.requestType == Ic705HandshakeCodec.TOKEN_REQUEST_RENEWAL &&
                    tokenPacket.header.requestReply == Ic705HandshakeCodec.REQUEST_REPLY_RESPONSE
                ) {
                    when (tokenPacket.responseCode) {
                        0 -> Unit
                        -1 -> {
                            updateRemoteId(tokenPacket.header.senderId)
                            controlWire.updateTokens(tokenPacket.header.tokenRequest, tokenPacket.header.token)
                            if (state().connectionRequestAuthorized) {
                                // A later -1 invalidates the established authorization.
                                // Reusing the old reducer facts would leave the UI in
                                // RECEIVING without reopening potentially new stream ports.
                                dispatch(
                                    Ic705RxSessionEngine.Event.RecoverableFailure(
                                        "token reauthorization required",
                                    ),
                                )
                            } else {
                                dispatch(Ic705RxSessionEngine.Event.ConnectionRequestAuthorized)
                            }
                        }
                        else -> dispatch(
                            Ic705RxSessionEngine.Event.RecoverableFailure("token renewal rejected"),
                        )
                    }
                }
            }
            Ic705ConnectionInfoCodec.PACKET_SIZE -> {
                val announcement = Ic705ConnectionInfoCodec.decodeAnnouncement(data, localId)
                if (!announcement.isBusy) {
                    updateRemoteId(announcement.header.senderId)
                    controlWire.acceptAnnouncement(announcement)
                    // Preserve the fact first so the reducer suppresses a redundant blank 0x90.
                    dispatch(Ic705RxSessionEngine.Event.ConnectionInfoReceived)
                    if (!state().connectionRequestAuthorized) {
                        dispatch(Ic705RxSessionEngine.Event.ConnectionRequestAuthorized)
                    }
                } else if (
                    state().connectionInfoSent &&
                    announcement.busyClientName == config.clientName
                ) {
                    // kappanhang treats the post-request busy 0x90 for its own client as
                    // the positive "serial and audio request success" signal. wfview
                    // independently uses the client-name field to distinguish our claim
                    // from another owner's busy announcement. Default radio data ports
                    // are adjacent to the configured control port.
                    defaultStreamEndpoints()?.let { endpoints ->
                        dispatch(Ic705RxSessionEngine.Event.StatusEndpointsReceived(endpoints))
                    }
                }
            }
            Ic705HandshakeCodec.STATUS_PACKET_SIZE -> {
                val status = Ic705HandshakeCodec.decodeStatusPacket(data, localId)
                if (
                    status.isAuthenticated &&
                    status.isConnected &&
                    status.civPort != 0 &&
                    status.audioPort != 0
                ) {
                    dispatch(
                        Ic705RxSessionEngine.Event.StatusEndpointsReceived(
                            Ic705RxSessionEngine.StreamEndpoints(status.civPort, status.audioPort),
                        ),
                    )
                } else {
                    dispatch(
                        Ic705RxSessionEngine.Event.StatusNotReady(
                            errorCode = status.errorCode,
                            disconnectFlag = status.disconnectFlag,
                        ),
                    )
                }
            }
            else -> Unit
        }
    }

    fun login(localId: Int, remoteId: Int?): ByteArray {
        val innerSequence = controlWire.loginInnerSequence()
        return Ic705HandshakeCodec.encodeLoginRequest(
            sequence = 0,
            senderId = localId,
            receiverId = requireNotNull(remoteId),
            innerSequence = innerSequence,
            tokenRequest = controlWire.tokenRequest,
            token = controlWire.radioToken,
            username = config.username,
            password = config.passwordValue(),
            clientName = config.clientName,
        )
    }

    fun confirmToken(localId: Int, remoteId: Int?, token: Int): ByteArray {
        controlWire.updateRadioToken(token)
        return Ic705HandshakeCodec.encodeTokenConfirm(
            sequence = 0,
            senderId = localId,
            receiverId = requireNotNull(remoteId),
            innerSequence = controlWire.nextInnerSequence(),
            tokenRequest = controlWire.tokenRequest,
            token = controlWire.radioToken,
        )
    }

    fun renewToken(localId: Int, remoteId: Int): ByteArray =
        Ic705HandshakeCodec.encodeTokenRenewal(
            sequence = 0,
            senderId = localId,
            receiverId = remoteId,
            innerSequence = controlWire.nextInnerSequence(),
            tokenRequest = controlWire.tokenRequest,
            token = controlWire.radioToken,
        )

    fun deleteToken(localId: Int, remoteId: Int): ByteArray? =
        if (controlWire.radioToken == 0) null else Ic705HandshakeCodec.encodeTokenDelete(
            sequence = 0,
            senderId = localId,
            receiverId = remoteId,
            innerSequence = controlWire.nextInnerSequence(),
            tokenRequest = controlWire.tokenRequest,
            token = controlWire.radioToken,
        )

    fun connectionInfo(localId: Int, remoteId: Int?, localCivPort: Int?, localAudioPort: Int?): ByteArray {
        val announcement = requireNotNull(controlWire.connectionAnnouncement)
        return Ic705ConnectionInfoCodec.encodeParameters(
            Ic705ConnectionParameters(
                sequence = 0,
                senderId = localId,
                receiverId = requireNotNull(remoteId),
                innerSequence = controlWire.nextInnerSequence(),
                tokenRequest = controlWire.tokenRequest,
                token = controlWire.radioToken,
                radioIdentityBlock = announcement.radioIdentityBlock,
                radioName = announcement.radioName,
                username = config.username,
                localCivPort = localCivPort ?: (config.controlPort + 1),
                localAudioPort = localAudioPort ?: (config.controlPort + 2),
                receiveEnabled = true,
                // The radio expects full-duplex LPCM capability during LAN negotiation.
                transmitEnabled = true,
            ),
        )
    }

    private fun defaultStreamEndpoints(): Ic705RxSessionEngine.StreamEndpoints? {
        if (config.controlPort > 0xffff - 2) return null
        return Ic705RxSessionEngine.StreamEndpoints(
            civPort = config.controlPort + 1,
            audioPort = config.controlPort + 2,
        )
    }
}
