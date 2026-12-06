// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import android.util.Log

import java.io.Closeable
import net.ab0oo.aprs.parser.APRSPacket
import org.aprsdroid.app.backend.encodeIc705AprsPcm
import org.aprsdroid.app.ic705.protocol.Ic705CivDatagramCodec
import org.aprsdroid.app.ic705.session.Ic705PttActions
import org.aprsdroid.app.ic705.session.Ic705PttState
import org.aprsdroid.app.ic705.session.Ic705PttStateMachine
import org.aprsdroid.app.ic705.session.Ic705TxAudioPacketizer

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.aprsdroid.app.audio.PcmSink
import org.aprsdroid.app.diagnostic.AppLog
import org.aprsdroid.app.ic705.protocol.Ic705CivChannelAction
import org.aprsdroid.app.ic705.protocol.Ic705ControlPacketCodec
import org.aprsdroid.app.ic705.protocol.Ic705HandshakeCodec
import org.aprsdroid.app.ic705.protocol.Ic705ProtocolException
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole
import org.aprsdroid.app.ic705.transport.Ic705DatagramChannelFactory
import org.aprsdroid.app.ic705.transport.Ic705DatagramSocketFactory
import org.aprsdroid.app.ic705.transport.Ic705ReceivedDatagram
import org.aprsdroid.app.ic705.transport.Ic705UdpChannel

/**
 * Runtime coordinator for an IC-705 LAN session, managing both RX audio streaming
 * and TX audio via CI-V and PTT control.
 *
 * Handles UDP control handshake/ping maintenance, CI-V commands and responses,
 * audio RX demodulation stream ingestion, and PTT state machine transitions with
 * TX audio packetization for packet transmission.
 */
class Ic705RxSession internal constructor(
    private val config: Ic705RxSessionConfig,
    audioSink: PcmSink,
    private val callbacks: Ic705RxSessionCallbacks,
    private val channelFactory: Ic705DatagramChannelFactory,
    private val controlExecutor: ScheduledExecutorService,
    audioExecutor: ThreadPoolExecutor,
    private val randomInt: () -> Int,
    private val monotonicMillis: () -> Long,
    private val wireProfile: Ic705RxWireProfile = Ic705RxWireProfile.WFVIEW,
) : Ic705RadioSession {
    constructor(
        config: Ic705RxSessionConfig,
        audioSink: PcmSink,
        callbacks: Ic705RxSessionCallbacks = Ic705RxSessionCallbacks(),
        socketFactory: Ic705DatagramSocketFactory,
    ) : this(
        config = config,
        audioSink = audioSink,
        callbacks = callbacks,
        channelFactory = channelFactory(socketFactory),
        controlExecutor = Executors.newSingleThreadScheduledExecutor(
            namedDaemonThreadFactory("IC-705 RX session"),
        ),
        audioExecutor = newAudioExecutor(),
        randomInt = SecureRandom()::nextInt,
        monotonicMillis = { System.nanoTime() / 1_000_000L },
        wireProfile = Ic705RxWireProfile.WFVIEW,
    )

    internal constructor(
        config: Ic705RxSessionConfig,
        audioSink: PcmSink,
        callbacks: Ic705RxSessionCallbacks,
        socketFactory: Ic705DatagramSocketFactory,
        wireProfile: Ic705RxWireProfile,
    ) : this(
        config = config,
        audioSink = audioSink,
        callbacks = callbacks,
        channelFactory = channelFactory(socketFactory),
        controlExecutor = Executors.newSingleThreadScheduledExecutor(
            namedDaemonThreadFactory("IC-705 RX session"),
        ),
        audioExecutor = newAudioExecutor(),
        randomInt = SecureRandom()::nextInt,
        monotonicMillis = { System.nanoTime() / 1_000_000L },
        wireProfile = wireProfile,
    )

    private val audioLifecycleLock = Any()
    private val pttStartLock = Any()
    private val udpChannels = Ic705SessionChannels(
        config, channelFactory, wireProfile, randomInt, monotonicMillis, audioLifecycleLock,
    )
    private val scheduledTasks = Ic705SessionTaskRegistry()

    private val streamWatchdog = Ic705SessionStreamWatchdog(
        timing = config.timing,
        monotonicMillis = monotonicMillis,
        lastReceiveClock = { role ->
            udpChannels[role]?.takeIf { it.remoteId != null }?.lastReceivedAtMillis
        },
        context = { "phase=${engineState.phase} generation=$generation" },
        pauseStream = ::pauseStreamForRecovery,
        rediscoverStream = ::startDiscoveryProbes,
        resumeStream = ::resumeRecoveredStream,
        reportRecovery = { event -> safeCallback { callbacks.onStreamRecovery(event) } },
        escalate = { role -> dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("$role timeout")) },
    )

    private val pttStateMachine: Ic705PttStateMachine = Ic705PttStateMachine(
        actions = object : Ic705PttActions {
            override fun sendCivFrame(frame: ByteArray) {
                val runtime = checkNotNull(udpChannels[Ic705ChannelRole.CIV]) {
                    "CI-V channel is unavailable"
                }
                runtime.sendCivFrame(frame)
            }

            override fun sendAudioDatagram(datagram: ByteArray) {
                udpChannels[Ic705ChannelRole.AUDIO]?.sendUntracked(datagram)
            }

            override fun onStateChanged(state: Ic705PttState) {
                if (state == Ic705PttState.RX_IDLE) streamWatchdog.onPttIdle()
            }
        },
        radioAddress = config.radioCivAddress,
        watchdogExecutor = controlExecutor,
        onReleaseFailed = {
            submitForGeneration(generation) {
                reportIssue(Ic705RxSessionIssueCode.PTT_RELEASE_FAILED, Ic705ChannelRole.CIV)
            }
        },
    )

    @Volatile
    private var engineState = Ic705RxSessionEngine.State()

    @Volatile
    private var generation = 0L

    private val controlHandshake = Ic705ControlHandshake(
        config = config,
        profile = wireProfile,
        state = { engineState },
        dispatch = { dispatch(it) },
    )
    private var discoveredRadioAddress: InetAddress? = null
    private var txStartPending = false

    /** Accessed only by the control executor. */
    private var restartResetDeliveredByClose = false

    private val transmitAudio = Ic705SessionTransmitAudio(
        ptt = pttStateMachine,
        monotonicMillis = monotonicMillis,
        isClosed = { closed },
        phase = { engineState.phase },
        isCurrentAudio = { udpChannels[Ic705ChannelRole.AUDIO] === it && !closingSockets },
    )

    private val shutdown = Ic705SessionShutdown(
        controlExecutor = controlExecutor,
        audioExecutor = audioExecutor,
        txExecutor = transmitAudio.executor,
        ptt = pttStateMachine,
        pttStartLock = pttStartLock,
        dispatchStop = { onComplete -> dispatch(Ic705RxSessionEngine.Event.Stop, onComplete) },
        applyTransition = ::applyTransition,
    )

    private val receiveAudio = Ic705SessionAudio(
        sink = audioSink,
        executor = audioExecutor,
        lifecycleLock = audioLifecycleLock,
        isCurrent = { generation == it && !closed },
        submitForGeneration = { expectedGeneration, block ->
            submitForGeneration(expectedGeneration, block = block)
        },
        onReset = { reset -> safeCallback { callbacks.onAudioReset(reset) } },
        onFirstAudio = { dispatch(Ic705RxSessionEngine.Event.FirstAudio) },
        onIssue = { code, packet -> reportIssue(code, Ic705ChannelRole.AUDIO, packet) },
    )

    private val closed: Boolean
        get() = shutdown.isClosed

    private val closingSockets: Boolean
        get() = shutdown.closingSockets

    override val state: Ic705RxSessionEngine.State
        get() = engineState

    override fun start() {
        check(!closed) { "IC-705 RX session is closed" }
        AppLog.i(LOG_TAG, "session_start", mapOf("config" to config.toString()))
        controlExecutor.execute { dispatch(Ic705RxSessionEngine.Event.Start) }
    }

    override fun stop() {
        if (closed) return
        AppLog.i(LOG_TAG, "session_stop")
        try {
            controlExecutor.execute {
                if (!closed) dispatch(Ic705RxSessionEngine.Event.Stop)
            }
        } catch (error: RejectedExecutionException) {
            if (!closed) throw error
        }
    }

    override val isTransmitting: Boolean
        get() = pttStateMachine.isTransmitting

    /** APRSdroid compatibility entry point. The backend adapter supplies PCM directly. */
    override fun transmit(packet: APRSPacket): Boolean = transmitPcm(encodeIc705AprsPcm(packet))

    internal fun transmitPcm(samples: ShortArray): Boolean {
        val txSnapshot = synchronized(audioLifecycleLock) {
            if (txStartPending || transmitAudio.isRunning || pttStateMachine.isTransmitting) {
                Log.w(TAG, "transmit() rejected: a transmission is already active")
                return false
            }
            val cooldownRemaining = transmitAudio.cooldownRemainingMillis()
            if (cooldownRemaining > 0) {
                Log.w(TAG, "transmit() rejected by cooldown guard (${cooldownRemaining}ms remaining)")
                return false
            }
            if (engineState.phase != Ic705RxSessionEngine.Phase.RECEIVING) {
                Log.w(TAG, "transmit() rejected: engine phase is ${engineState.phase}")
                return false
            }
            if (closed) {
                Log.w(TAG, "transmit() rejected: session is closed")
                return false
            }
            val snapshot = udpChannels.snapshot
            val audioRuntime = udpChannels[Ic705ChannelRole.AUDIO]
            val audioIds = snapshot.channels[Ic705ChannelRole.AUDIO]
            val audioRemoteId = audioIds?.remoteId
            if (audioRuntime == null || audioRemoteId == null) {
                Log.w(TAG, "transmit() rejected: audio runtime/remoteId is null (audio=$audioRemoteId)")
                return false
            }
            txStartPending = true
            Triple(snapshot, requireNotNull(audioIds), audioRuntime)
        }
        val (snapshot, audioIds, audioRuntime) = txSnapshot
        val packetizer = Ic705TxAudioPacketizer(
            senderId = audioIds.localId,
            receiverId = requireNotNull(audioIds.remoteId),
            initialOuterSequence = snapshot.txOuterSequence,
            initialAudioSequence = snapshot.txAudioSequence,
        )
        val datagrams = try {
            packetizer.packetize(samples)
        } catch (error: Exception) {
            synchronized(audioLifecycleLock) { txStartPending = false }
            throw error
        }
        val sequenceCommitted = synchronized(audioLifecycleLock) {
            if (udpChannels.snapshot.resetEpoch != snapshot.resetEpoch || closed) {
                txStartPending = false
                false
            } else {
                udpChannels.commitTxSequences(
                    outerSequence = packetizer.outerSequence,
                    audioSequence = packetizer.audioSequence,
                )
                true
            }
        }
        if (!sequenceCommitted) return false

        val started = try {
            synchronized(pttStartLock) {
                if (
                    closed || closingSockets || engineState.phase != Ic705RxSessionEngine.Phase.RECEIVING ||
                    udpChannels[Ic705ChannelRole.AUDIO] !== audioRuntime
                ) {
                    false
                } else {
                    pttStateMachine.beginTransmission()
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "transmit() failed to send PTT ON", error)
            synchronized(audioLifecycleLock) { txStartPending = false }
            reportIssue(Ic705RxSessionIssueCode.SOCKET_IO, Ic705ChannelRole.CIV)
            return false
        }
        try {
            if (!started) {
                Log.w(TAG, "transmit() pttStateMachine.beginTransmission() returned false")
                return false
            }
            transmitAudio.start(datagrams, audioRuntime)
            return true
        } finally {
            synchronized(audioLifecycleLock) { txStartPending = false }
        }
    }

    override fun close() {
        close(onClosed = {})
    }

    /** Calls [onClosed] after sockets close and the audio worker has exited. */
    override fun close(onClosed: () -> Unit) {
        shutdown.close(onClosed)
    }

    private fun dispatch(event: Ic705RxSessionEngine.Event, onComplete: (() -> Unit)? = null) {
        if (shutdown.deferIfWaiting(event, onComplete)) return
        val transition = Ic705RxSessionEngine.reduce(engineState, event)
        if (Ic705RxSessionEngine.Action.CloseSockets !in transition.actions) {
            applyTransition(event, onComplete)
            return
        }
        shutdown.awaitRelease(event, onComplete)
    }

    private fun applyTransition(event: Ic705RxSessionEngine.Event, onComplete: (() -> Unit)?) {
        try {
            val previousState = engineState
            val transition = Ic705RxSessionEngine.reduce(previousState, event)
            engineState = transition.state
            logEngineEvent(event, previousState, transition.state)
            if (previousState != transition.state) {
                safeCallback { callbacks.onStateChanged(transition.state) }
                updateStageTimeout(transition.state)
            }
            transition.actions.forEach(::executeAction)
        } finally {
            onComplete?.invoke()
        }
    }

    private fun executeAction(action: Ic705RxSessionEngine.Action) {
        AppLog.i(LOG_TAG, "session_action", mapOf("action" to describeAction(action)))
        try {
            when (action) {
                Ic705RxSessionEngine.Action.OpenSockets -> openSockets()
                Ic705RxSessionEngine.Action.CloseSockets -> closeSockets(sendProtocolClose = true)
                Ic705RxSessionEngine.Action.SendDiscovery -> startDiscovery(Ic705ChannelRole.CONTROL)
                Ic705RxSessionEngine.Action.SendLogin -> sendLogin()
                is Ic705RxSessionEngine.Action.SendTokenConfirmation -> {
                    sendTokenConfirmation(action.token)
                }
                Ic705RxSessionEngine.Action.ScheduleConnectionInfoSettle -> {
                    scheduleConnectionInfoSettle()
                }
                Ic705RxSessionEngine.Action.SendConnectionInfo -> {
                    sendConnectionInfo()
                }
                Ic705RxSessionEngine.Action.ScheduleConnectionInfoRetry -> {
                    scheduleConnectionInfoRetry()
                }
                Ic705RxSessionEngine.Action.CancelConnectionInfoTimers -> {
                    cancelConnectionInfoTimers()
                }
                is Ic705RxSessionEngine.Action.SendOpenStreams -> openStreams(action.endpoints)
                is Ic705RxSessionEngine.Action.ScheduleRetry -> {
                    if (!pttStateMachine.isTransmitting && !closed) scheduleRetry(action.attempt, action.cooldown)
                }
                Ic705RxSessionEngine.Action.CancelRetryTimer -> cancelTask(TASK_RETRY)
                Ic705RxSessionEngine.Action.NotifyAudioDiscontinuity -> {
                    if (restartResetDeliveredByClose) {
                        restartResetDeliveredByClose = false
                    } else {
                        receiveAudio.reset(Ic705AudioResetReason.SESSION_RESTART)
                    }
                }
            }
        } catch (_: IOException) {
            reportIssue(Ic705RxSessionIssueCode.SOCKET_IO, null)
            dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("socket I/O"))
        } catch (_: RuntimeException) {
            reportIssue(Ic705RxSessionIssueCode.MALFORMED_PACKET, null)
            dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("session action failed"))
        }
    }

    private fun openSockets() {
        closeSockets(sendProtocolClose = false)
        val currentGeneration = generation
        discoveredRadioAddress = null
        controlHandshake.reset(if (wireProfile.randomizeTokenRequest) randomInt() and 0xffff else 0)
        receiveAudio.resetFirstAudio()
        udpChannels.open(
            onDatagram = { runtime, datagram -> onTransportDatagram(currentGeneration, runtime, datagram) },
            onError = { role -> onTransportError(currentGeneration, role) },
        )
        startFixedTask(
            key = TASK_WATCHDOG,
            initialDelayMillis = config.timing.watchdogPeriodMillis,
            periodMillis = config.timing.watchdogPeriodMillis,
            expectedGeneration = currentGeneration,
            block = { streamWatchdog.tick(pttStateMachine) },
        )
        dispatch(Ic705RxSessionEngine.Event.SocketsOpened)
    }

    private fun closeSockets(sendProtocolClose: Boolean) {
        pttStateMachine.forceRelease("Sockets closing")
        cancelAllTasks()
        restartResetDeliveredByClose = false
        val shouldNotifyAudioReset = synchronized(audioLifecycleLock) {
            generation += 1
            receiveAudio.detach()
        }
        if (shouldNotifyAudioReset) {
            restartResetDeliveredByClose = true
            safeCallback {
                callbacks.onAudioReset(Ic705AudioReset(Ic705AudioResetReason.SESSION_RESTART))
            }
        }
        if (sendProtocolClose) bestEffortProtocolClose()
        udpChannels.close()
        streamWatchdog.clearRecoveries()
        discoveredRadioAddress = null
        controlHandshake.reset()
        receiveAudio.resetFirstAudio()
    }

    private fun bestEffortProtocolClose() {
        val civ = udpChannels[Ic705ChannelRole.CIV]
        if (civ?.remoteId != null) {
            runCatching {
                civ.sendTracked(
                    civ.civOpenClosePacket(Ic705CivChannelAction.CLOSE),
                )
            }
        }
        val control = udpChannels[Ic705ChannelRole.CONTROL]
        if (control?.remoteId != null) {
            runCatching {
                controlHandshake.deleteToken(control.localId, requireNotNull(control.remoteId))?.let { packet ->
                    control.sendTracked(packet)
                }
            }
        }
        udpChannels.runtimes.forEach { runtime ->
            if (runtime.remoteId != null) {
                runCatching {
                    runtime.sendUntracked(runtime.controlPacket(Ic705ControlPacketCodec.TYPE_DISCONNECT))
                }
            }
        }
    }

    private fun onTransportDatagram(
        expectedGeneration: Long,
        runtime: Ic705SessionChannels.Runtime,
        datagram: Ic705ReceivedDatagram,
    ) {
        val role = runtime.role
        if (role == Ic705ChannelRole.AUDIO && looksLikeIc705Audio(datagram.data)) {
            receiveAudio.enqueue(
                generation = expectedGeneration,
                data = datagram.data,
                markActivity = { runtime.lastReceivedAtMillis.set(monotonicMillis()) },
                localId = { runtime.localId },
            )
        } else {
            submitForGeneration(expectedGeneration, acceptDuringClose = role == Ic705ChannelRole.CIV) {
                if ((!closingSockets && !closed) || role == Ic705ChannelRole.CIV) {
                    handleDatagram(runtime, datagram)
                }
            }
        }
    }

    private fun onTransportError(expectedGeneration: Long, role: Ic705ChannelRole) {
        submitForGeneration(expectedGeneration) {
            reportIssue(Ic705RxSessionIssueCode.SOCKET_IO, role)
            dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("$role socket I/O"))
        }
    }

    private fun handleDatagram(runtime: Ic705SessionChannels.Runtime, datagram: Ic705ReceivedDatagram) {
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
                    handleControlSessionPacket(datagram.data)
                }
                isIc705VariableRetransmit(datagram.data) -> runtime.retransmit(datagram.data)
                role == Ic705ChannelRole.CIV &&
                    datagram.data.size > Ic705CivDatagramCodec.HEADER_SIZE &&
                    (datagram.data[0x10].toInt() and 0xff) == Ic705CivDatagramCodec.CIV_MARKER -> {
                    handleCivDatagram(runtime, datagram.data)
                }
                else -> Unit
            }
        } catch (_: IOException) {
            reportIssue(Ic705RxSessionIssueCode.SOCKET_IO, role)
            dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("$role socket I/O"))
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

    private fun handleCivDatagram(runtime: Ic705SessionChannels.Runtime, data: ByteArray) {
        val civPacket = Ic705CivDatagramCodec.decode(data, expectedReceiverId = runtime.localId)
        pttStateMachine.onCivReceived(civPacket.civFrame)
        safeCallback { callbacks.onCivFrame(civPacket.civFrame) }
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
                onChannelDiscovered(runtime, packet.senderId, source)
            }
            Ic705ControlPacketCodec.TYPE_READY -> onChannelReady(runtime)
            Ic705ControlPacketCodec.TYPE_DISCONNECT -> {
                dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("radio disconnected"))
            }
        }
    }

    private fun onChannelDiscovered(
        runtime: Ic705SessionChannels.Runtime,
        remoteId: Int,
        source: InetSocketAddress,
    ) {
        if (runtime.remoteId != null && !wireProfile.repeatReadyOnDuplicateDiscovery) return
        runtime.remoteId = remoteId
        runtime.channel.setRemoteEndpoint(source, lockSource = true)
        if (runtime.role == Ic705ChannelRole.CONTROL) discoveredRadioAddress = source.address
        cancelTask(discoveryTask(runtime.role))
        cancelTask(discoveryTimeoutTask(runtime.role))
        if (wireProfile.startPingBeforeReady) startPing(runtime.role)
        runtime.sendUntracked(runtime.controlPacket(Ic705ControlPacketCodec.TYPE_READY, wireProfile.readySequence))
        if (runtime.role == Ic705ChannelRole.CONTROL) {
            dispatch(Ic705RxSessionEngine.Event.ControlDiscovered)
        } else if (runtime.role == Ic705ChannelRole.AUDIO) {
            receiveAudio.install(generation, runtime.localId, remoteId)
        }
    }

    private fun onChannelReady(runtime: Ic705SessionChannels.Runtime) {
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

    private fun handleControlSessionPacket(data: ByteArray) {
        val control = udpChannels.getValue(Ic705ChannelRole.CONTROL)
        controlHandshake.receive(data, control.localId) { control.remoteId = it }
    }

    private fun sendLogin() {
        val control = udpChannels.getValue(Ic705ChannelRole.CONTROL)
        control.sendTracked(controlHandshake.login(control.localId, control.remoteId))
    }

    private fun sendTokenConfirmation(token: Int) {
        val control = udpChannels.getValue(Ic705ChannelRole.CONTROL)
        control.sendTracked(controlHandshake.confirmToken(control.localId, control.remoteId, token))
        startFixedTask(
            key = TASK_TOKEN_RENEWAL,
            initialDelayMillis = config.timing.tokenRenewalMillis,
            periodMillis = config.timing.tokenRenewalMillis,
            expectedGeneration = generation,
            block = ::sendTokenRenewal,
        )
    }

    private fun sendTokenRenewal() {
        val control = udpChannels[Ic705ChannelRole.CONTROL] ?: return
        val remoteId = control.remoteId ?: return
        control.sendTracked(controlHandshake.renewToken(control.localId, remoteId))
    }

    private fun sendConnectionInfo() {
        val control = udpChannels.getValue(Ic705ChannelRole.CONTROL)
        control.sendTracked(
            controlHandshake.connectionInfo(
                control.localId,
                control.remoteId,
                udpChannels[Ic705ChannelRole.CIV]?.channel?.localPort,
                udpChannels[Ic705ChannelRole.AUDIO]?.channel?.localPort,
            ),
        )
    }

    private fun openStreams(endpoints: Ic705RxSessionEngine.StreamEndpoints) {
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

    private fun startDiscovery(role: Ic705ChannelRole) {
        val currentGeneration = generation
        startDiscoveryProbes(role, currentGeneration)
        replaceTask(
            discoveryTimeoutTask(role),
            controlExecutor.schedule(
                {
                    if (generation == currentGeneration && udpChannels[role]?.remoteId == null) {
                        dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("$role discovery timeout"))
                    }
                },
                config.timing.discoveryTimeoutMillis,
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    private fun startDiscoveryProbes(role: Ic705ChannelRole) =
        startDiscoveryProbes(role, generation)

    private fun startDiscoveryProbes(role: Ic705ChannelRole, currentGeneration: Long) {
        udpChannels[role]?.sendDiscoveryProbe()
        startFixedTask(
            key = discoveryTask(role),
            initialDelayMillis = config.timing.discoveryPeriodMillis,
            periodMillis = config.timing.discoveryPeriodMillis,
            expectedGeneration = currentGeneration,
        ) { udpChannels[role]?.sendDiscoveryProbe() }
    }

    private fun startPing(role: Ic705ChannelRole) {
        val currentGeneration = generation
        udpChannels[role]?.sendPing()
        startFixedTask(
            key = pingTask(role),
            initialDelayMillis = config.timing.pingPeriodMillis,
            periodMillis = config.timing.pingPeriodMillis,
            expectedGeneration = currentGeneration,
        ) { udpChannels[role]?.sendPing() }
    }

    private fun startIdle(role: Ic705ChannelRole) {
        startFixedTask(
            key = idleTask(role),
            initialDelayMillis = config.timing.idleCheckPeriodMillis,
            periodMillis = config.timing.idleCheckPeriodMillis,
            expectedGeneration = generation,
        ) {
            val runtime = udpChannels[role] ?: return@startFixedTask
            runtime.sendIdleIfDue()
        }
    }

    private fun pauseStreamForRecovery(role: Ic705ChannelRole) {
        cancelTask(pingTask(role))
        cancelTask(idleTask(role))
        cancelTask(discoveryTask(role))
        cancelTask(discoveryTimeoutTask(role))
        if (role == Ic705ChannelRole.AUDIO) receiveAudio.recoverStream()
    }

    private fun resumeRecoveredStream(role: Ic705ChannelRole) {
        cancelTask(discoveryTask(role))
        cancelTask(discoveryTimeoutTask(role))
        startPing(role)
        if (role == Ic705ChannelRole.CIV && wireProfile.sendTrackedIdle) startIdle(role)
    }

    private fun scheduleConnectionInfoSettle() =
        scheduleConnectionInfoTimer(Ic705ConnectionInfoTimer.SETTLE)

    private fun scheduleConnectionInfoRetry() =
        scheduleConnectionInfoTimer(Ic705ConnectionInfoTimer.RETRY)

    private fun scheduleConnectionInfoTimer(timer: Ic705ConnectionInfoTimer) {
        cancelTask(timer.conflictingTaskKey)
        val expectedGeneration = generation
        replaceTask(
            timer.taskKey,
            controlExecutor.schedule(
                {
                    if (generation == expectedGeneration && !closed) {
                        dispatch(ic705ConnectionInfoTimerEvent(timer))
                    }
                },
                ic705ConnectionInfoTimerDelayMillis(config.timing, timer),
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    private fun cancelConnectionInfoTimers() {
        cancelTask(Ic705ConnectionInfoTimer.SETTLE.taskKey)
        cancelTask(Ic705ConnectionInfoTimer.RETRY.taskKey)
    }

    private fun scheduleRetry(
        attempt: Int,
        cooldown: Ic705RxSessionEngine.RetryCooldown,
    ) {
        if (!config.autoReconnect) {
            dispatch(Ic705RxSessionEngine.Event.RetryDisabled)
            return
        }
        val delay = ic705ReconnectDelayMillis(config.timing, attempt, cooldown)
        val expectedGeneration = generation
        replaceTask(
            TASK_RETRY,
            controlExecutor.schedule(
                {
                    if (generation == expectedGeneration && !closed) {
                        dispatch(Ic705RxSessionEngine.Event.RetryTimerFired)
                    }
                },
                delay,
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    private fun updateStageTimeout(state: Ic705RxSessionEngine.State) {
        val timeoutMillis = ic705HandshakeTimeoutMillis(config.timing, state.phase)
        if (timeoutMillis == null) {
            cancelTask(TASK_STAGE_TIMEOUT)
            return
        }
        val expectedGeneration = generation
        replaceTask(
            TASK_STAGE_TIMEOUT,
            controlExecutor.schedule(
                {
                    if (
                        generation == expectedGeneration &&
                        !closed &&
                        engineState == state
                    ) {
                        dispatch(
                            Ic705RxSessionEngine.Event.RecoverableFailure(
                                "${state.phase} handshake timeout",
                            ),
                        )
                    }
                },
                timeoutMillis,
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    private fun startFixedTask(
        key: String,
        initialDelayMillis: Long,
        periodMillis: Long,
        expectedGeneration: Long,
        block: () -> Unit,
    ) {
        replaceTask(
            key,
            controlExecutor.scheduleWithFixedDelay(
                {
                    if (generation == expectedGeneration && !closed) {
                        try {
                            block()
                        } catch (_: IOException) {
                            reportIssue(Ic705RxSessionIssueCode.SOCKET_IO, null)
                            dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("scheduled I/O"))
                        } catch (_: RuntimeException) {
                            reportIssue(Ic705RxSessionIssueCode.MALFORMED_PACKET, null)
                            dispatch(Ic705RxSessionEngine.Event.RecoverableFailure("scheduled task failed"))
                        }
                    }
                },
                initialDelayMillis,
                periodMillis,
                TimeUnit.MILLISECONDS,
            ),
        )
    }

    private fun replaceTask(key: String, task: ScheduledFuture<*>) {
        scheduledTasks.replace(key, task)
    }

    private fun cancelTask(key: String) {
        scheduledTasks.cancel(key)
    }

    private fun cancelAllTasks() {
        scheduledTasks.cancelAll()
    }

    private fun submitForGeneration(
        expectedGeneration: Long,
        acceptDuringClose: Boolean = false,
        block: () -> Unit,
    ) {
        if (closed && !acceptDuringClose) return
        try {
            controlExecutor.execute {
                if (generation == expectedGeneration && (!closed || acceptDuringClose)) block()
            }
        } catch (_: RejectedExecutionException) {
            // Normal close race: a receive callback can arrive after executor shutdown.
        }
    }

    /**
     * Credential-free trace of the handshake.
     *
     * The engine event/action stream is the only record of where radio bring-up stopped.
     * It is persisted for every session generation, including sessions started from the
     * on-device diagnostic screen, which keeps its event list in memory only. Payloads,
     * tokens, usernames and passwords are never logged; [config] already redacts them.
     */
    private fun logEngineEvent(
        event: Ic705RxSessionEngine.Event,
        previousState: Ic705RxSessionEngine.State,
        state: Ic705RxSessionEngine.State,
    ) {
        AppLog.i(
            LOG_TAG,
            "session_event",
            mapOf(
                "event" to describeEvent(event),
                "phase" to state.phase.name,
                "retry_attempt" to state.retryAttempt,
            ),
        )
        if (previousState.phase != state.phase || previousState.failureReason != state.failureReason) {
            AppLog.i(
                LOG_TAG,
                "session_phase",
                mapOf(
                    "from" to previousState.phase.name,
                    "to" to state.phase.name,
                    "failure_reason" to state.failureReason,
                ),
            )
        }
    }

    private fun describeEvent(event: Ic705RxSessionEngine.Event): String = when (event) {
        is Ic705RxSessionEngine.Event.LoginRejected -> "LoginRejected(${event.reason})"
        is Ic705RxSessionEngine.Event.StatusNotReady ->
            "StatusNotReady(error=${event.errorCode}, disconnect=${event.disconnectFlag})"
        is Ic705RxSessionEngine.Event.StatusEndpointsReceived ->
            "StatusEndpointsReceived(civ=${event.endpoints.civPort}, audio=${event.endpoints.audioPort})"
        is Ic705RxSessionEngine.Event.RecoverableFailure -> "RecoverableFailure(${event.reason})"
        else -> event.javaClass.simpleName
    }

    private fun describeAction(action: Ic705RxSessionEngine.Action): String = when (action) {
        is Ic705RxSessionEngine.Action.ScheduleRetry ->
            "ScheduleRetry(attempt=${action.attempt}, cooldown=${action.cooldown})"
        is Ic705RxSessionEngine.Action.SendOpenStreams ->
            "SendOpenStreams(civ=${action.endpoints.civPort}, audio=${action.endpoints.audioPort})"
        else -> action.javaClass.simpleName
    }

    private fun reportIssue(
        code: Ic705RxSessionIssueCode,
        role: Ic705ChannelRole?,
        packet: Ic705PacketDiagnostic? = null,
    ) {
        safeCallback { callbacks.onIssue(Ic705RxSessionIssue(code, role, packet)) }
    }

    private fun safeCallback(block: () -> Unit) {
        runCatching(block)
    }

    private fun discoveryTask(role: Ic705ChannelRole) = "discovery-$role"
    private fun discoveryTimeoutTask(role: Ic705ChannelRole) = "discovery-timeout-$role"
    private fun pingTask(role: Ic705ChannelRole) = "ping-$role"
    private fun idleTask(role: Ic705ChannelRole) = "idle-$role"

    private companion object {
        const val TAG = "Ic705RxSession"
        const val LOG_TAG = "IC705.SESSION"
        const val TASK_WATCHDOG = "watchdog"
        const val TASK_TOKEN_RENEWAL = "token-renewal"
        const val TASK_RETRY = "retry"
        const val TASK_STAGE_TIMEOUT = "stage-timeout"
    }
}

private fun channelFactory(socketFactory: Ic705DatagramSocketFactory): Ic705DatagramChannelFactory =
    Ic705DatagramChannelFactory { role, localAddress, onDatagram, onError ->
        Ic705UdpChannel(
            role = role,
            localAddress = localAddress,
            socketFactory = socketFactory,
            onDatagram = onDatagram,
            onError = onError,
        )
    }

private fun namedDaemonThreadFactory(name: String): ThreadFactory = ThreadFactory { runnable ->
    Thread(runnable, name).apply { isDaemon = true }
}

private fun newAudioExecutor(): ThreadPoolExecutor = ThreadPoolExecutor(
    1,
    1,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(64),
    namedDaemonThreadFactory("IC-705 RX audio"),
    ThreadPoolExecutor.AbortPolicy(),
)
