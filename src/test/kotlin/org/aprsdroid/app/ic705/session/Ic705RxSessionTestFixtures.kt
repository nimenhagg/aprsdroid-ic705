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

internal class SessionHarness(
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

internal class TestClock {
    val now = AtomicLong(1_000L)
    val reads = AtomicInteger()

    fun read(): Long {
        reads.incrementAndGet()
        return now.get()
    }
}

internal class ManualTask(
    private val future: ScheduledFuture<Any?>,
    val command: Runnable,
    val delay: Long,
    private val record: (String) -> Unit,
) : ScheduledFuture<Any?> by future {
    override fun cancel(mayInterruptIfRunning: Boolean): Boolean =
        future.cancel(mayInterruptIfRunning).also { if (it) record("cancel:$delay") }
}

internal class DeferredExecuteScheduler : ScheduledThreadPoolExecutor(1) {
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
internal class ManualScheduler(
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

internal class FakeChannelFactory(private val record: (String) -> Unit) : Ic705DatagramChannelFactory {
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

internal class FakeChannel(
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

internal object NoOpPcmSink : PcmSink {
    override val format = PcmFormat(
        sampleRateHz = Ic705AudioPacketCodec.SAMPLE_RATE_HZ,
        channelCount = 1,
        encoding = PcmEncoding.PCM_16_LE,
    )

    override fun write(buffer: ShortArray, offset: Int, length: Int) = Unit
    override fun close() = Unit
}

internal class CountingPcmSink : PcmSink {
    override val format = NoOpPcmSink.format
    val writeCount = AtomicInteger()

    override fun write(buffer: ShortArray, offset: Int, length: Int) {
        writeCount.addAndGet(length)
    }

    override fun close() = Unit
}

internal class BlockingPcmSink(private val blockOnWrite: Int = 1) : PcmSink {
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


internal const val CONNECTION_REQUEST_TYPE = 0x03
internal const val CLIENT_TOKEN_REQUEST = 0x1234
internal const val RADIO_TOKEN_REQUEST = 0x4567
internal const val RADIO_TOKEN = 0x23456789
internal const val CONTROL_LOCAL_ID = 0x0117A029
internal const val RIGPLANE_CONTROL_LOCAL_ID = 0x0001A029
internal const val CIV_LOCAL_ID = 0x0117A02A
internal const val AUDIO_LOCAL_ID = 0x0117A02B
internal const val RADIO_ID = 0x33445566
internal const val CIV_RADIO_ID = 0x44556677
internal const val AUDIO_RADIO_ID = 0x55667711
internal const val RADIO_CIV_PORT = 50_002
internal const val RADIO_AUDIO_PORT = 50_003
internal const val BARRIER_TIMEOUT_SECONDS = 2L

internal val RADIO_ADDRESS = InetSocketAddress(InetAddress.getByName("192.0.2.1"), 50_001)

internal val pttOffSuffix = listOf<Byte>(0x1c, 0x00, 0x00, 0xfd.toByte())
internal val pttQuerySuffix = listOf<Byte>(0x1c, 0x00, 0xfd.toByte())

internal fun testTxPacket() = Parser.parseAX25(
    Packet("APRS", "N0CALL", emptyArray(), Packet.AX25_CONTROL_APRS,
        Packet.AX25_PROTOCOL_NO_LAYER_3, "!4903.50N/07201.75W-Test".toByteArray(),
    ).bytesWithoutCRC(),
)

internal fun testConfig(timing: Ic705RxSessionTiming, autoReconnect: Boolean = false) = Ic705RxSessionConfig(
    radioAddress = RADIO_ADDRESS.address,
    controlPort = RADIO_ADDRESS.port,
    username = "N0CALL",
    password = "test-password",
    autoReconnect = autoReconnect,
    timing = timing,
)

internal fun discoverySend(role: Ic705ChannelRole): String =
    "send:$role:${Ic705ControlPacketCodec.TYPE_ARE_YOU_THERE}"

internal fun List<String>.recoveries(): List<String> = filter { it.startsWith("recovery:") }

internal fun radioId(role: Ic705ChannelRole): Int = when (role) {
    CONTROL -> RADIO_ID
    CIV -> CIV_RADIO_ID
    AUDIO -> AUDIO_RADIO_ID
}

internal fun streamControlPacket(role: Ic705ChannelRole, localId: Int, type: Int): ByteArray =
    Ic705ControlPacketCodec.encode(Ic705ControlPacket(type, 0, radioId(role), localId))

internal fun quietTiming() = Ic705RxSessionTiming(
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

internal fun watchdogTiming() = quietTiming().copy(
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

internal fun loginAccepted(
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

internal fun tokenRenewalAuthorization(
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

internal fun connectionAnnouncement(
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

internal fun connectedStatus(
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

internal fun audioDatagram(audioSequence: Int, pcmSample: Int, receiverId: Int = AUDIO_LOCAL_ID): ByteArray =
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

internal fun authenticatedPacket(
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

internal fun looksLikeAudioPayload(data: ByteArray): Boolean =
    data.size > Ic705AudioPacketCodec.HEADER_SIZE &&
        runCatching {
            Ic705WireByteOrder.readInt32Le(data, 0x00) == data.size &&
                Ic705WireByteOrder.readUInt16Be(data, 0x16) ==
                data.size - Ic705AudioPacketCodec.HEADER_SIZE
        }.getOrDefault(false)
