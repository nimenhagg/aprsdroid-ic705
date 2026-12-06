// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.backend

import android.content.Context
import android.location.Location
import android.os.Build
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import net.ab0oo.aprs.parser.APRSPacket
import org.aprsdroid.app.Ax25PacketConsumer
import org.aprsdroid.app.Ax25SubmitSink
import org.aprsdroid.app.R
import org.aprsdroid.app.audio.Ax25CallsignException
import org.aprsdroid.app.backend.Ic705AprsRadioSession
import org.aprsdroid.app.audio.Ax25PayloadEncodingException
import org.aprsdroid.app.audio.FeedableAfskDecoder
import org.aprsdroid.app.audio.GraywolfUnavailableException
import org.aprsdroid.app.audio.PcmFormat
import org.aprsdroid.app.audio.PcmSink
import org.aprsdroid.app.diagnostic.AppLog
import org.aprsdroid.app.diagnostic.Ic705DiagnosticState
import org.aprsdroid.app.ic705.android.Ic705AndroidSocketFactoryProvider
import org.aprsdroid.app.ic705.civ.Ic705CivParser
import org.aprsdroid.app.ic705.protocol.Ic705AudioPacketCodec
import org.aprsdroid.app.ic705.protocol.Ic705CivCommands
import org.aprsdroid.app.ic705.session.Ic705PacketRejectionKind
import org.aprsdroid.app.ic705.session.Ic705RadioSession
import org.aprsdroid.app.ic705.session.Ic705RxSession
import org.aprsdroid.app.ic705.session.Ic705RxSessionCallbacks
import org.aprsdroid.app.ic705.session.Ic705RxSessionConfig
import org.aprsdroid.app.ic705.session.Ic705RxSessionEngine
import org.aprsdroid.app.ic705.transport.Ic705DatagramSocketFactory

/** Minimal Android-facing surface the controller needs from [org.aprsdroid.app.AprsService]. */
interface Ic705BackendService {
    fun postPosterStarted()

    /** Transient radio-link state; the APRS service itself remains alive while reconnecting. */
    fun postLinkOn(link: Int) {}
    fun postLinkOff(link: Int) {}

    fun postAbort(message: String)
    fun postSubmit(text: String)
    fun getString(resId: Int): String
    fun onFrequencyChanged(frequencyMhz: Float) {}
    fun onGpsLocation(location: Location) {}
}

/** Parsed IC-705 connection settings, decoupled from SharedPreferences for JVM tests. */
interface Ic705BackendPrefs {
    val address: String
    val controlPort: Int
    val username: String
    val password: String
    val civAddress: Int get() = Ic705CivCommands.DEFAULT_RADIO_ADDRESS
    val model: String get() = "IC-705"
    val syncFreq: Boolean get() = false
    val useGps: Boolean get() = false
}

/** Creates the radio session for a resolved socket factory. */
fun interface Ic705RadioSessionFactory {
    fun create(
        config: Ic705RxSessionConfig,
        audioSink: PcmSink,
        callbacks: Ic705RxSessionCallbacks,
        socketFactory: Ic705DatagramSocketFactory,
    ): Ic705RadioSession
}

/** Creates the demodulator sink that turns PCM into raw AX.25 frames. */
fun interface Ic705DecoderFactory {
    fun create(format: PcmFormat, onPacket: (ByteArray) -> Unit): PcmSink
}

/**
 * Testable lifecycle logic for the IC-705 Wi-Fi backend (full-duplex RX + TX).
 *
 * The radio session deliberately keeps its own reconnect disabled in production:
 * an Android Network handle is generation-specific and cannot safely be reused
 * after Wi-Fi changes. Recoverable session failures are therefore promoted to
 * this controller, which fully closes the old generation, waits for close to
 * complete, backs off, then calls [socketFactoryProvider] again before creating
 * a new decoder/session pair.
 *
 * Only [Ic705RxSessionEngine.Phase.RECEIVING] is externally reported as a live
 * IC-705 link. The APRS service remains running through recovery, but the link is
 * reported down as soon as a previously healthy session leaves RECEIVING.
 *
 * [fixedPortReuseCooldownMillis] is applied after the old generation's close
 * callback completes and before a recoverable generation may rebind the fixed
 * IC-705 UDP ports. Production wiring sets this to two seconds; tests may inject
 * zero when they only need to verify retry ordering.
 */
class Ic705WifiBackendController(
    private val service: Ic705BackendService,
    private val prefs: Ic705BackendPrefs,
    private val sdkAtLeast: (Int) -> Boolean,
    private val socketFactoryProvider: () -> Ic705DatagramSocketFactory?,
    private val sessionFactory: Ic705RadioSessionFactory,
    private val decoderFactory: Ic705DecoderFactory = Ic705DecoderFactory { format, onPacket ->
        FeedableAfskDecoder(format, onPacket)
    },
    private val reconnectScheduler: Ic705ReconnectScheduler = Ic705ExecutorReconnectScheduler(),
    private val reconnectBackoff: Ic705ReconnectBackoff = Ic705ReconnectBackoff(),
    private val fixedPortReuseCooldownMillis: Long = 0L,
    private val sessionGate: Ic705SessionGate = Ic705SessionGate(),
    private val scheduleCloseDeadline: (Long, () -> Unit) -> Ic705RetryHandle = Ic705CloseDeadline::schedule,
) {
    private val stopped = AtomicBoolean(false)
    private val startRequested = AtomicBoolean(false)
    private val startedReported = AtomicBoolean(false)
    private val nextGeneration = AtomicLong(0L)
    private val lock = Any()
    private val packetConsumer = Ax25PacketConsumer(
        Ax25SubmitSink { service.postSubmit(it) },
        TAG,
    )

    @Volatile
    private var config: Ic705RxSessionConfig? = null

    @Volatile
    private var activeGeneration: Long = NO_GENERATION

    @Volatile
    private var session: Ic705RadioSession? = null

    @Volatile
    private var decoder: PcmSink? = null

    private var activeLease: Ic705SessionGate.Lease? = null
    private var linkReportedUp = false
    private var retryAttempt = 0
    private var pendingRetry: Ic705RetryHandle? = null

    init {
        require(fixedPortReuseCooldownMillis >= 0L)
    }

    /** Startup completes asynchronously at RECEIVING; returns false like other async backends. */
    fun start(): Boolean {
        if (!startRequested.compareAndSet(false, true)) return false
        AppLog.i(
            "IC705",
            "backend_start",
            mapOf("radio_address" to prefs.address, "control_port" to prefs.controlPort),
        )
        Ic705DiagnosticState.set("controller", "STARTING")
        if (!sdkAtLeast(22)) return fail(R.string.ic705_backend_requires_api_22)

        AppLog.i(
            "IC705",
            "backend_config",
            mapOf(
                "radio_address" to prefs.address,
                "control_port" to prefs.controlPort,
                "model" to prefs.model,
                "civ_address" to prefs.civAddress,
                "username_set" to prefs.username.isNotBlank(),
                "password_set" to prefs.password.isNotEmpty(),
            ),
        )

        // Name the missing field. The generic "check address, port, username and password"
        // message previously sent field reports hunting the wrong setting.
        val blankField = when {
            prefs.address.isBlank() -> "address"
            prefs.username.isBlank() -> "username"
            else -> null
        }
        if (blankField != null) {
            AppLog.e("IC705", "invalid_settings", mapOf("field" to blankField, "reason" to "blank"))
            Ic705DiagnosticState.set("settings_issue", "${blankField}_blank")
            return fail(
                when (blankField) {
                    "address" -> R.string.ic705_backend_missing_address
                    else -> R.string.ic705_backend_missing_username
                },
            )
        }
        Ic705DiagnosticState.set("settings_issue", null)

        val parsedConfig = runCatching {
            Ic705RxSessionConfig(
                radioAddress = InetAddress.getByName(prefs.address),
                controlPort = prefs.controlPort,
                username = prefs.username,
                password = prefs.password,
                clientName = "APRSdroid",
                // Reconnect above this layer so each generation gets a fresh Android Network.
                autoReconnect = false,
                radioCivAddress = prefs.civAddress,
            )
        }.getOrElse { error ->
            AppLog.e("IC705", "invalid_settings", error = error)
            return fail(R.string.ic705_backend_invalid_settings)
        }
        config = parsedConfig

        // Preserve the stage-1 contract: an initial start without Wi-Fi fails cleanly.
        // Once a real session exists, recoverable failures use backend-level retries.
        connectNewGeneration(parsedConfig, initialAttempt = true)
        return false
    }

    fun update(packet: APRSPacket): String {
        AppLog.i("IC705", "tx_requested")
        if (stopped.get()) {
            AppLog.w("IC705", "tx_rejected", mapOf("reason" to "controller_stopped"))
            return service.getString(R.string.ic705_backend_not_connected)
        }
        val activeSession = synchronized(lock) { session }
        if (activeSession == null) {
            AppLog.w("IC705", "tx_rejected", mapOf("reason" to "session_null"))
            return service.getString(R.string.ic705_backend_not_connected)
        }
        if (activeSession.state.phase != Ic705RxSessionEngine.Phase.RECEIVING) {
            AppLog.w(
                "IC705",
                "tx_rejected",
                mapOf("reason" to "wrong_phase", "phase" to activeSession.state.phase),
            )
            return service.getString(R.string.ic705_backend_not_connected)
        }
        if (activeSession.isTransmitting) {
            AppLog.w("IC705", "tx_rejected", mapOf("reason" to "already_transmitting"))
            return service.getString(R.string.ic705_backend_tx_busy)
        }
        val ok = try {
            activeSession.transmit(packet)
        } catch (error: Ax25PayloadEncodingException) {
            AppLog.w("IC705", "tx_rejected", mapOf("reason" to "rf_text_encoding"))
            return service.getString(R.string.ic705_backend_tx_text_unsupported)
        } catch (error: Ax25CallsignException) {
            AppLog.w("IC705", "tx_rejected", mapOf("reason" to "callsign_length"))
            return service.getString(R.string.e_toolong_callsign)
        }
        AppLog.i("IC705", "tx_submit_result", mapOf("accepted" to ok))
        Ic705DiagnosticState.set("ptt_asserted_possible", activeSession.isTransmitting)
        return if (ok) {
            service.getString(R.string.ic705_backend_tx_ok)
        } else {
            service.getString(R.string.ic705_backend_tx_busy)
        }
    }

    /** Idempotent stop; cancels backoff and never blocks the Service caller on session close. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        AppLog.i("IC705", "backend_stop")
        Ic705DiagnosticState.set("controller", "STOPPING")

        val closing: ClosingGeneration
        synchronized(lock) {
            pendingRetry?.cancel()
            pendingRetry = null
            closing = detachActiveLocked()
        }
        reconnectScheduler.close()
        closeGeneration(closing) {
            Ic705DiagnosticState.set("controller", "STOPPED")
            Ic705DiagnosticState.clearSession()
            AppLog.i("IC705", "backend_stopped")
        }
    }

    private fun connectNewGeneration(
        sessionConfig: Ic705RxSessionConfig,
        initialAttempt: Boolean,
    ) {
        if (stopped.get()) return

        // This call is intentionally repeated for every recovery attempt so an
        // obsolete Android Network object is never carried into a new session.
        val socketFactory = runCatching(socketFactoryProvider).onFailure { error ->
            AppLog.e("IC705", "socket_factory_failed", error = error)
        }.getOrNull()
        if (socketFactory == null) {
            AppLog.w("IC705", "wifi_socket_factory_unavailable", mapOf("initial" to initialAttempt))
            if (initialAttempt) fail(R.string.ic705_backend_no_wifi) else scheduleReconnect()
            return
        }

        val (gateStatus, lease) = sessionGate.acquire()
        when (gateStatus) {
            Ic705SessionGate.Status.BUSY -> {
                scheduleReconnect()
                return
            }
            Ic705SessionGate.Status.UNAVAILABLE -> {
                fail(R.string.ic705_backend_close_incomplete)
                return
            }
            Ic705SessionGate.Status.AVAILABLE -> Unit
        }
        checkNotNull(lease)
        val generation = nextGeneration.incrementAndGet()
        AppLog.i("IC705", "generation_create", mapOf("generation" to generation, "initial" to initialAttempt))
        Ic705DiagnosticState.set("generation", generation)
        Ic705DiagnosticState.set("controller", "CONNECTING")
        Ic705DiagnosticState.set("possible_stale_generation", false)
        var newDecoder: PcmSink? = null
        var newSession: Ic705RadioSession? = null
        var installed = false
        try {
            val decoderForCallbacks = decoderFactory.create(
                PcmFormat(sampleRateHz = Ic705AudioPacketCodec.SAMPLE_RATE_HZ),
            ) { data ->
                if (isActive(generation)) packetConsumer.accept(data)
            }
            newDecoder = decoderForCallbacks
            newSession = sessionFactory.create(
                config = sessionConfig,
                audioSink = decoderForCallbacks,
                callbacks = Ic705RxSessionCallbacks(
                    onStateChanged = { state -> onSessionState(generation, state) },
                    onCivFrame = { frame ->
                        if (isActive(generation)) {
                            handleCivFrame(frame)
                        }
                    },
                    onAudioReset = { reset ->
                        if (isActive(generation)) {
                            AppLog.w(
                                "IC705",
                                "audio_reset",
                                mapOf("generation" to generation, "reason" to reset.reason),
                            )
                            runCatching(decoderForCallbacks::reset)
                        }
                    },
                    onStreamRecovery = { recovery ->
                        if (isActive(generation)) {
                            AppLog.w(
                                "IC705",
                                "stream_recovery",
                                mapOf(
                                    "generation" to generation,
                                    "role" to recovery.role,
                                    "outcome" to recovery.outcome,
                                    "attempt" to recovery.attempt,
                                    "age_ms" to recovery.ageMillis,
                                ),
                            )
                            Ic705DiagnosticState.set("stream_recovery_role", recovery.role)
                            Ic705DiagnosticState.set("stream_recovery_outcome", recovery.outcome)
                            Ic705DiagnosticState.set("stream_recovery_attempt", recovery.attempt)
                        }
                    },
                    onIssue = { issue ->
                        if (isActive(generation)) {
                            val packet = issue.packet
                            val possibleStaleGeneration =
                                generation > 1 &&
                                    packet?.rejection == Ic705PacketRejectionKind.RECEIVER_OTHER
                            AppLog.w(
                                "IC705",
                                "session_issue",
                                mapOf(
                                    "generation" to generation,
                                    "code" to issue.code,
                                    "channel" to issue.channel,
                                    "packet_length" to packet?.length,
                                    "declared_length" to packet?.declaredLength,
                                    "common_type" to packet?.commonType,
                                    "receiver_kind" to packet?.receiverKind,
                                    "payload_length" to packet?.payloadLength,
                                    "request_reply" to packet?.requestReply,
                                    "request_type" to packet?.requestType,
                                    "rejection" to packet?.rejection,
                                    "possible_stale_generation" to possibleStaleGeneration,
                                ),
                            )
                            if (possibleStaleGeneration) {
                                Ic705DiagnosticState.set("possible_stale_generation", true)
                            }
                        }
                    },
                ),
                socketFactory = socketFactory,
            )

            synchronized(lock) {
                if (!stopped.get()) {
                    check(session == null && decoder == null && activeLease == null) {
                        "new IC-705 generation created before previous generation closed"
                    }
                    activeGeneration = generation
                    session = newSession
                    decoder = newDecoder
                    activeLease = lease
                    installed = true
                    newSession.start()
                }
            }
            if (!installed) closeGeneration(ClosingGeneration(newSession, newDecoder, lease))
        } catch (error: Exception) {
            AppLog.e("IC705", "generation_create_failed", mapOf("generation" to generation), error)
            val closing = if (installed) {
                synchronized(lock) {
                    if (activeGeneration == generation) detachActiveLocked() else null
                }
            } else {
                ClosingGeneration(newSession, newDecoder, lease)
            }
            closing?.let {
                closeGeneration(it) {
                    if (!stopped.get()) {
                        when {
                            error is GraywolfUnavailableException -> fail(R.string.ic705_decoder_unavailable)
                            initialAttempt -> fail(R.string.ic705_backend_invalid_settings)
                            else -> scheduleReconnect()
                        }
                    }
                }
            }
        }
    }

    private fun handleCivFrame(frame: ByteArray) {
        if (prefs.syncFreq) {
            val freqMhz = Ic705CivParser.parseOperatingFrequency(frame)
            if (freqMhz != null) {
                AppLog.i("IC705", "civ_freq_sync", mapOf("freq_mhz" to freqMhz))
                service.onFrequencyChanged(freqMhz.toFloat())
            }
        }
        if (prefs.useGps) {
            val nmeaPos = Ic705CivParser.parseGpsSentence(frame)
            if (nmeaPos != null) {
                AppLog.i("IC705", "civ_gps_pos", mapOf("lat" to nmeaPos.latitude, "lon" to nmeaPos.longitude))
                service.onGpsLocation(nmeaPos.toLocation())
            }
        }
    }

    private fun onSessionState(generation: Long, state: Ic705RxSessionEngine.State) {
        if (!isActive(generation)) return

        val transmitting = synchronized(lock) { session?.isTransmitting == true }
        Ic705DiagnosticState.set("generation", generation)
        Ic705DiagnosticState.set("phase", state.phase)
        Ic705DiagnosticState.set("failure_reason", state.failureReason)
        Ic705DiagnosticState.set("ptt_asserted_possible", transmitting)
        AppLog.i(
            "IC705",
            "session_state",
            mapOf(
                "generation" to generation,
                "phase" to state.phase,
                "failure_reason" to state.failureReason,
                "retry_attempt" to state.retryAttempt,
                "transmitting" to transmitting,
            ),
        )

        val linkTransition = synchronized(lock) {
            if (activeGeneration != generation) {
                LinkTransition.NONE
            } else if (state.phase == Ic705RxSessionEngine.Phase.RECEIVING) {
                if (linkReportedUp) LinkTransition.NONE else {
                    linkReportedUp = true
                    LinkTransition.UP
                }
            } else {
                if (!linkReportedUp) LinkTransition.NONE else {
                    linkReportedUp = false
                    LinkTransition.DOWN
                }
            }
        }
        when (linkTransition) {
            LinkTransition.UP -> {
                AppLog.i("IC705", "link_state", mapOf("generation" to generation, "state" to "UP"))
                service.postLinkOn(R.string.p_conn_ic705)
            }
            LinkTransition.DOWN -> {
                AppLog.w(
                    "IC705",
                    "link_state",
                    mapOf("generation" to generation, "state" to "DOWN", "phase" to state.phase),
                )
                Ic705DiagnosticState.set("controller", "RECOVERING")
                service.postLinkOff(R.string.p_conn_ic705)
            }
            LinkTransition.NONE -> Unit
        }

        when (state.phase) {
            Ic705RxSessionEngine.Phase.RECEIVING -> {
                synchronized(lock) {
                    if (activeGeneration == generation) retryAttempt = 0
                }
                Ic705DiagnosticState.set("controller", "CONNECTED")
                Ic705DiagnosticState.set("reconnect_attempt", 0)
                if (!stopped.get() && startedReported.compareAndSet(false, true)) {
                    service.postPosterStarted()
                }
            }

            // This backend owns retries. Arm the deadline before the session runs
            // the recovery transition's potentially blocking CloseSockets action.
            Ic705RxSessionEngine.Phase.RECONNECT_WAIT -> recoverGeneration(generation)
            Ic705RxSessionEngine.Phase.FAILED -> failGeneration(generation)

            else -> Unit
        }
    }

    /** Fully close the old fixed-port generation before a reconnect timer is armed. */
    private fun recoverGeneration(generation: Long) {
        AppLog.w("IC705", "generation_recover", mapOf("generation" to generation))
        Ic705DiagnosticState.set("controller", "RECOVERING")
        val closing = synchronized(lock) {
            if (activeGeneration != generation || stopped.get()) return
            detachActiveLocked()
        }
        closeGeneration(closing) {
            if (!stopped.get()) scheduleReconnect(fixedPortReuseCooldownMillis)
        }
    }

    /** Unrecoverable session failures still follow the Service abort/error path. */
    private fun failGeneration(generation: Long) {
        AppLog.e("IC705", "generation_failed", mapOf("generation" to generation))
        Ic705DiagnosticState.set("controller", "FAILED")
        val closing = synchronized(lock) {
            if (activeGeneration != generation || stopped.get()) return
            detachActiveLocked()
        }
        closeGeneration(closing) {
            if (!stopped.get()) service.postAbort(service.getString(R.string.ic705_backend_failed))
        }
    }

    private fun scheduleReconnect(minimumDelayMillis: Long = 0L) {
        if (stopped.get()) return
        val scheduled: Ic705RetryHandle
        synchronized(lock) {
            if (stopped.get() || pendingRetry != null) return
            val attempt = retryAttempt++
            val backoffDelay = reconnectBackoff.delayMillis(attempt)
            val delay = maxOf(backoffDelay, minimumDelayMillis.coerceAtLeast(0L))
            AppLog.i(
                "IC705",
                "reconnect_scheduled",
                mapOf(
                    "attempt" to attempt,
                    "delay_ms" to delay,
                    "backoff_delay_ms" to backoffDelay,
                    "minimum_delay_ms" to minimumDelayMillis,
                ),
            )
            Ic705DiagnosticState.set("reconnect_attempt", attempt)
            scheduled = reconnectScheduler.schedule(delay) {
                val shouldRun = synchronized(lock) {
                    pendingRetry = null
                    !stopped.get()
                }
                if (shouldRun) {
                    AppLog.i("IC705", "reconnect_execute", mapOf("attempt" to attempt))
                    config?.let { connectNewGeneration(it, initialAttempt = false) }
                }
            }
            pendingRetry = scheduled
        }
    }

    private fun isActive(generation: Long): Boolean =
        !stopped.get() && activeGeneration == generation

    /** Must be called under [lock]. Invalidates callbacks before close begins. */
    private fun detachActiveLocked(): ClosingGeneration {
        val closing = ClosingGeneration(session, decoder, activeLease)
        activeLease = null
        activeGeneration = NO_GENERATION
        linkReportedUp = false
        session = null
        decoder = null
        return closing
    }

    private fun closeGeneration(closing: ClosingGeneration, onClosed: () -> Unit = {}) {
        val closingSession = closing.session
        if (closingSession == null && closing.decoder == null) {
            closing.lease?.release()
            onClosed()
            return
        }

        val outcomeReported = AtomicBoolean(false)
        val cleanupStarted = AtomicBoolean(false)
        val deadline = scheduleCloseDeadline(CLOSE_DEADLINE_MILLIS) {
            if (outcomeReported.compareAndSet(false, true)) {
                closing.lease?.markUnavailable()
                AppLog.e("IC705", "generation_close_timeout", mapOf("decoder_close_started" to cleanupStarted.get()))
                Ic705DiagnosticState.set("controller", "CLOSE_TIMEOUT")
                if (!stopped.get()) service.postAbort(service.getString(R.string.ic705_backend_close_timeout))
            }
        }
        val finish: () -> Unit = finish@{
            if (!cleanupStarted.compareAndSet(false, true)) return@finish
            val decoderClosed = runCatching { closing.decoder?.close() }
                .onFailure { AppLog.e("IC705", "decoder_close_failed", error = it) }
                .isSuccess
            val pttUnconfirmed = closingSession?.isTransmitting == true
            if (pttUnconfirmed || !decoderClosed) closing.lease?.markUnavailable()
            else closing.lease?.release()
            if (!outcomeReported.compareAndSet(false, true)) return@finish
            deadline.cancel()
            if (pttUnconfirmed || !decoderClosed) {
                AppLog.e("IC705", "generation_close_incomplete", mapOf("ptt_unconfirmed" to pttUnconfirmed))
                Ic705DiagnosticState.set("controller", "CLOSE_INCOMPLETE")
                if (!stopped.get()) service.postAbort(service.getString(R.string.ic705_backend_close_incomplete))
                return@finish
            }
            onClosed()
        }
        if (closingSession == null) finish() else closingSession.close(finish)
    }

    private fun fail(message: Int): Boolean {
        AppLog.e("IC705", "backend_abort", mapOf("message_res" to message))
        Ic705DiagnosticState.set("controller", "FAILED")
        service.postAbort(service.getString(message))
        return false
    }

    private enum class LinkTransition {
        NONE,
        UP,
        DOWN,
    }

    private data class ClosingGeneration(
        val session: Ic705RadioSession?,
        val decoder: PcmSink?,
        val lease: Ic705SessionGate.Lease?,
    )

    companion object {
        private val processSessionGate = Ic705SessionGate()
        private const val CLOSE_DEADLINE_MILLIS = 5_000L
        private const val TAG = "APRSdroid.IC705"
        private const val NO_GENERATION = -1L
        private const val FIXED_PORT_REUSE_COOLDOWN_MS = 2_000L

        @JvmStatic
        fun createDefault(
            service: Ic705BackendService,
            prefs: Ic705BackendPrefs,
            context: Context,
        ): Ic705WifiBackendController = Ic705WifiBackendController(
            service = service,
            prefs = prefs,
            sdkAtLeast = { Build.VERSION.SDK_INT >= it },
            socketFactoryProvider = { Ic705AndroidSocketFactoryProvider.forCurrentWifi(context) },
            sessionFactory = { config, audioSink, callbacks, socketFactory ->
                Ic705AprsRadioSession(Ic705RxSession(config, audioSink, callbacks, socketFactory))
            },
            fixedPortReuseCooldownMillis = FIXED_PORT_REUSE_COOLDOWN_MS,
            sessionGate = processSessionGate,
        )
    }
}
