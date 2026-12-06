// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.aprsdroid.app.ic705.protocol.Ic705CivChannelAction
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole

/** Coordinates discovery, READY, and channel maintenance on the control executor. */
internal class Ic705SessionChannelLifecycle(
    private val config: Ic705RxSessionConfig,
    private val wireProfile: Ic705RxWireProfile,
    private val udpChannels: Ic705SessionChannels,
    private val controlExecutor: ScheduledExecutorService,
    private val tasks: Ic705SessionTaskRegistry,
    private val generation: () -> Long,
    private val startFixedTask: (String, Long, Long, () -> Unit) -> Unit,
    private val dispatch: (Ic705RxSessionEngine.Event) -> Unit,
    private val installAudio: (Long, Int, Int) -> Unit,
    private val audioReceiverInstalled: () -> Boolean,
) {
    private var discoveredRadioAddress: InetAddress? = null

    fun reset() {
        discoveredRadioAddress = null
    }

    fun onChannelDiscovered(
        runtime: Ic705SessionChannels.Runtime,
        remoteId: Int,
        source: InetSocketAddress,
    ) {
        if (runtime.remoteId != null && !wireProfile.repeatReadyOnDuplicateDiscovery) {
            if (runtime.role == Ic705ChannelRole.AUDIO && !audioReceiverInstalled()) {
                installAudio(generation(), runtime.localId, remoteId)
            }
            return
        }
        runtime.remoteId = remoteId
        runtime.channel.setRemoteEndpoint(source, lockSource = true)
        if (runtime.role == Ic705ChannelRole.CONTROL) discoveredRadioAddress = source.address
        tasks.cancel(discoveryTask(runtime.role))
        tasks.cancel(discoveryTimeoutTask(runtime.role))
        if (wireProfile.startPingBeforeReady) startPing(runtime.role)
        runtime.sendUntracked(runtime.controlPacket(Ic705ControlPacketCodec.TYPE_READY, wireProfile.readySequence))
        if (runtime.role == Ic705ChannelRole.CONTROL) {
            dispatch(Ic705RxSessionEngine.Event.ControlDiscovered)
        } else if (runtime.role == Ic705ChannelRole.AUDIO) {
            installAudio(generation(), runtime.localId, remoteId)
        }
    }

    fun onChannelReady(runtime: Ic705SessionChannels.Runtime) {
        when (runtime.role) {
            Ic705ChannelRole.CONTROL -> {
                if (!wireProfile.startPingBeforeReady) startPing(runtime.role)
                if (wireProfile.sendTrackedIdle) startIdle(runtime.role)
                dispatch(Ic705RxSessionEngine.Event.ControlReady)
            }
            Ic705ChannelRole.CIV -> {
                runtime.sendTracked(
                    runtime.civOpenClosePacket(Ic705CivChannelAction.OPEN),
                )
                if (wireProfile.sendTrackedIdle) startIdle(runtime.role)
                dispatch(Ic705RxSessionEngine.Event.CivReady)
            }
            Ic705ChannelRole.AUDIO -> dispatch(Ic705RxSessionEngine.Event.AudioReady)
        }
    }

    fun openStreams(endpoints: Ic705RxSessionEngine.StreamEndpoints) {
        val radioAddress = discoveredRadioAddress ?: config.radioAddress
        udpChannels[Ic705ChannelRole.CIV]?.channel?.setRemoteEndpoint(
            InetSocketAddress(radioAddress, endpoints.civPort),
            lockSource = false,
        )
        udpChannels[Ic705ChannelRole.AUDIO]?.channel?.setRemoteEndpoint(
            InetSocketAddress(radioAddress, endpoints.audioPort),
            lockSource = false,
        )
        startDiscovery(Ic705ChannelRole.CIV)
        startDiscovery(Ic705ChannelRole.AUDIO)
    }

    fun startDiscovery(role: Ic705ChannelRole) {
        val currentGeneration = generation()
        startDiscoveryProbes(role, currentGeneration)
        tasks.replace(
            discoveryTimeoutTask(role),
            controlExecutor.schedule(
                {
                    if (generation() == currentGeneration && udpChannels[role]?.remoteId == null) {
                        dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("$role discovery timeout"))
                    }
                },
                config.timing.discoveryTimeoutMillis,
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    fun startDiscoveryProbes(role: Ic705ChannelRole) =
        startDiscoveryProbes(role, generation())

    private fun startDiscoveryProbes(role: Ic705ChannelRole, currentGeneration: Long) {
        udpChannels[role]?.sendDiscoveryProbe()
        startFixedTask(
            discoveryTask(role),
            config.timing.discoveryPeriodMillis,
            currentGeneration,
        ) { udpChannels[role]?.sendDiscoveryProbe() }
    }

    private fun startPing(role: Ic705ChannelRole) {
        val currentGeneration = generation()
        udpChannels[role]?.sendPing()
        startFixedTask(
            pingTask(role),
            config.timing.pingPeriodMillis,
            currentGeneration,
        ) { udpChannels[role]?.sendPing() }
    }

    private fun startIdle(role: Ic705ChannelRole) {
        startFixedTask(
            idleTask(role),
            config.timing.idleCheckPeriodMillis,
            generation(),
        ) {
            udpChannels[role]?.sendIdleIfDue()
        }
    }

    fun pauseStreamForRecovery(role: Ic705ChannelRole) {
        tasks.cancel(pingTask(role))
        tasks.cancel(idleTask(role))
        tasks.cancel(discoveryTask(role))
        tasks.cancel(discoveryTimeoutTask(role))
    }

    fun resumeRecoveredStream(role: Ic705ChannelRole) {
        tasks.cancel(discoveryTask(role))
        tasks.cancel(discoveryTimeoutTask(role))
        startPing(role)
        if (role == Ic705ChannelRole.CIV && wireProfile.sendTrackedIdle) startIdle(role)
    }

    private fun discoveryTask(role: Ic705ChannelRole) = "discovery-$role"
    private fun discoveryTimeoutTask(role: Ic705ChannelRole) = "discovery-timeout-$role"
    private fun pingTask(role: Ic705ChannelRole) = "ping-$role"
    private fun idleTask(role: Ic705ChannelRole) = "idle-$role"
}
