// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import org.aprsdroid.app.audio.PcmSink

/** Owns the queued RX work and its receiver. UDP admission never takes the lifecycle lock. */
internal class Ic705SessionAudio(
    private val sink: PcmSink,
    private val executor: ThreadPoolExecutor,
    private val lifecycleLock: Any,
    private val isCurrent: (Long) -> Boolean,
    private val submitForGeneration: (Long, () -> Unit) -> Unit,
    private val onReset: (Ic705AudioReset) -> Unit,
    private val onFirstAudio: () -> Unit,
    private val onIssue: (Ic705RxSessionIssueCode, Ic705PacketDiagnostic?) -> Unit,
) {
    private var receiver: Ic705RxAudioReceiver? = null
    private var wroteAudio = false

    @Volatile
    private var firstAudioReported = false

    fun install(generation: Long, localId: Int, remoteId: Int) {
        synchronized(lifecycleLock) {
            if (!isCurrent(generation)) return
            receiver = Ic705RxAudioReceiver(
                localId = localId,
                radioId = remoteId,
                sink = sink,
                onDiscontinuity = { discontinuity ->
                    if (isCurrent(generation)) {
                        // Reset downstream before accepting the first PCM after the gap.
                        onReset(Ic705AudioReset(Ic705AudioResetReason.UDP_DISCONTINUITY, discontinuity))
                    }
                },
            )
        }
    }

    fun enqueue(
        generation: Long,
        data: ByteArray,
        markActivity: () -> Unit,
        localId: () -> Int,
    ) {
        val task = Runnable {
            try {
                val result = synchronized(lifecycleLock) {
                    if (!isCurrent(generation)) return@Runnable
                    val activeReceiver = receiver ?: return@Runnable
                    activeReceiver.accept(data).also {
                        if (it == Ic705AudioReceiveResult.ACCEPTED) wroteAudio = true
                    }
                }
                markActivity()
                if (result == Ic705AudioReceiveResult.ACCEPTED && !firstAudioReported) {
                    submitForGeneration(generation) {
                        if (isCurrent(generation) && !firstAudioReported) {
                            firstAudioReported = true
                            onFirstAudio()
                        }
                    }
                }
            } catch (_: IllegalArgumentException) {
                submitForGeneration(generation) {
                    onIssue(Ic705RxSessionIssueCode.MALFORMED_PACKET, ic705PacketDiagnostic(data, localId()))
                }
            }
        }
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            if (executor.queue.poll() != null) {
                runCatching { executor.execute(task) }
                submitForGeneration(generation) {
                    onIssue(Ic705RxSessionIssueCode.AUDIO_DROP_OLDEST, null)
                }
            }
        }
    }

    fun reset(reason: Ic705AudioResetReason) {
        synchronized(lifecycleLock) { receiver?.reset() }
        onReset(Ic705AudioReset(reason))
    }

    fun recoverStream() {
        reset(Ic705AudioResetReason.STREAM_RECOVERY)
        synchronized(lifecycleLock) {
            executor.queue.clear()
            receiver = null
            wroteAudio = false
        }
    }

    fun hasReceiver(): Boolean = synchronized(lifecycleLock) { receiver != null }

    /** Call under the lifecycle lock when advancing the socket generation. */
    fun detach(): Boolean {
        executor.queue.clear()
        val hadAudio = wroteAudio
        receiver?.reset()
        receiver = null
        wroteAudio = false
        return hadAudio
    }

    /** Called by the control executor when opening or closing a socket generation. */
    fun resetFirstAudio() {
        firstAudioReported = false
    }
}
