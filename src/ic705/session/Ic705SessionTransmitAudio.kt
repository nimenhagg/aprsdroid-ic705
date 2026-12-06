// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import org.aprsdroid.app.ic705.protocol.Ic705AudioPacketCodec

/** Paces an admitted TX and reports when the resulting cooldown has elapsed. */
internal class Ic705SessionTransmitAudio(
    private val ptt: Ic705PttStateMachine,
    private val monotonicMillis: () -> Long,
    private val isClosed: () -> Boolean,
    private val phase: () -> Ic705RxSessionEngine.Phase,
    private val isCurrentAudio: (Ic705SessionChannels.Runtime) -> Boolean,
) {
    val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ic705-tx").apply { isDaemon = true }
    }

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    private var lastTxCompletedMonotonicMillis = 0L

    fun cooldownRemainingMillis(): Long =
        TX_COOLDOWN_GUARD_MILLIS - (monotonicMillis() - lastTxCompletedMonotonicMillis)

    fun start(datagrams: List<ByteArray>, audio: Ic705SessionChannels.Runtime) {
        isRunning = true
        ptt.onAudioStreamingStarted()
        try {
            executor.execute {
                try {
                    val startNs = System.nanoTime()

                    for ((index, datagram) in datagrams.withIndex()) {
                        if (!ptt.canStreamAudio || isClosed() || phase() != Ic705RxSessionEngine.Phase.RECEIVING) {
                            Log.w(
                                TAG,
                                "startTxAudioStreaming: aborted at packet $index " +
                                    "(canStreamAudio=${ptt.canStreamAudio}, pttState=${ptt.state}, " +
                                    "closed=${isClosed()}, phase=${phase()})",
                            )
                            break
                        }
                        val targetNs = startNs + (index * PACKET_DURATION_NS) - PRE_ROLL_NS
                        while (true) {
                            val diffNs = targetNs - System.nanoTime()
                            if (diffNs <= 0) break
                            if (diffNs > 3_000_000L) {
                                Thread.sleep(1)
                            } else {
                                Thread.yield()
                            }
                        }
                        if (!audio.sendTracked(datagram) {
                                isCurrentAudio(audio) && !isClosed() && ptt.state == Ic705PttState.TX_STREAMING
                            }
                        ) break
                    }

                    if (ptt.canStreamAudio && !isClosed()) {
                        ptt.onAudioStreamingFinished()
                        Thread.sleep(TX_DRAIN_WAIT_MILLIS)
                    }
                } catch (e: InterruptedException) {
                    Log.w(TAG, "startTxAudioStreaming: interrupted")
                    Thread.currentThread().interrupt()
                } catch (e: Throwable) {
                    Log.e(TAG, "startTxAudioStreaming: error during TX streaming", e)
                    ptt.forceRelease("Streaming error: ${e.message}")
                } finally {
                    ptt.finishTransmission()
                    complete()
                }
            }
        } catch (e: RejectedExecutionException) {
            Log.e(TAG, "startTxAudioStreaming: TX executor rejected execution", e)
            ptt.forceRelease("TX executor shut down")
            complete()
        } catch (e: Throwable) {
            Log.e(TAG, "startTxAudioStreaming: unexpected error", e)
            ptt.forceRelease("Unexpected error: ${e.message}")
            complete()
        }
    }

    private fun complete() {
        lastTxCompletedMonotonicMillis = monotonicMillis()
        isRunning = false
    }

    private companion object {
        const val TAG = "Ic705RxSession"
        const val TX_DRAIN_WAIT_MILLIS = 150L
        const val TX_COOLDOWN_GUARD_MILLIS = 300L
        const val PACKET_DURATION_NS =
            Ic705AudioPacketCodec.SAMPLES_PER_PACKET * 1_000_000_000L / Ic705AudioPacketCodec.SAMPLE_RATE_HZ
        // Fill the radio's jitter buffer before pacing at the PCM clock rate.
        const val PRE_ROLL_NS = 60_000_000L
    }
}
