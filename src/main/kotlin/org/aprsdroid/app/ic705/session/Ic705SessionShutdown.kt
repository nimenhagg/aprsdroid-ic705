// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.aprsdroid.app.diagnostic.AppLog

/** Coordinates transitions that close sockets and completion of terminal session close. */
internal class Ic705SessionShutdown(
    private val controlExecutor: ScheduledExecutorService,
    private val audioExecutor: ExecutorService,
    private val txExecutor: ExecutorService,
    private val ptt: Ic705PttStateMachine,
    private val pttStartLock: Any,
    private val dispatchStop: (() -> Unit) -> Unit,
    private val applyTransition: (Ic705RxSessionEngine.Event, (() -> Unit)?) -> Unit,
) {
    private data class PendingTransition(
        val event: Ic705RxSessionEngine.Event,
        val onComplete: (() -> Unit)?,
    )

    private enum class ClosePhase {
        OPEN,
        CLOSING,
        CLOSED,
    }

    private val closePhase = AtomicReference<ClosePhase>(ClosePhase.OPEN)
    private val closeMonitor = Any()
    private val pendingCloseCallbacks = mutableListOf<() -> Unit>()

    // Pending transitions are confined to the control executor.
    private var pendingTransition: PendingTransition? = null

    val isClosed: Boolean
        get() = closePhase.get() != ClosePhase.OPEN

    @Volatile
    var closingSockets: Boolean = false
        private set

    fun close(onClosed: () -> Unit) {
        var initiateClose = false
        var alreadyComplete = false
        synchronized(closeMonitor) {
            when (closePhase.get()) {
                ClosePhase.OPEN -> {
                    pendingCloseCallbacks += onClosed
                    closePhase.set(ClosePhase.CLOSING)
                    initiateClose = true
                }
                ClosePhase.CLOSING -> pendingCloseCallbacks += onClosed
                ClosePhase.CLOSED -> alreadyComplete = true
                else -> error("Invalid session close phase")
            }
        }
        if (alreadyComplete) {
            runCatching(onClosed)
            return
        }
        if (!initiateClose) return

        // Interrupt cooperative writes before the control worker waits for the
        // audio lifecycle barrier, including close from a state callback.
        audioExecutor.shutdownNow()
        try {
            controlExecutor.execute {
                dispatchStop {
                    stopWorkers()
                    awaitWorkersTermination()
                    finishClose()
                }
            }
        } catch (_: RejectedExecutionException) {
            stopWorkers()
            Thread(
                {
                    awaitWorkersTermination()
                    finishClose()
                },
                "IC-705 RX close",
            ).apply {
                isDaemon = true
                start()
            }
        }
    }

    /** Stop supersedes a recovery while preserving a registered terminal completion. */
    fun deferIfWaiting(event: Ic705RxSessionEngine.Event, onComplete: (() -> Unit)?): Boolean {
        val pending = pendingTransition ?: return false
        if (event == Ic705RxSessionEngine.Event.Stop) {
            pendingTransition = PendingTransition(event, onComplete ?: pending.onComplete)
        }
        return true
    }

    fun awaitRelease(event: Ic705RxSessionEngine.Event, onComplete: (() -> Unit)?) {
        val needsRelease = synchronized(pttStartLock) {
            closingSockets = true
            ptt.isTransmitting
        }
        pendingTransition = PendingTransition(event, onComplete)
        if (needsRelease) {
            // CI-V replies and PTT OFF retries both need this executor and an open socket.
            ptt.forceRelease("Session leaving receive mode")
        }
        finishReleaseBeforeClose(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PTT_CLOSE_WAIT_MILLIS))
    }

    private fun finishReleaseBeforeClose(deadlineNanos: Long) {
        if (ptt.isTransmitting && System.nanoTime() < deadlineNanos) {
            controlExecutor.schedule({ finishReleaseBeforeClose(deadlineNanos) }, 25, TimeUnit.MILLISECONDS)
            return
        }
        if (ptt.isTransmitting) AppLog.w(LOG_TAG, "ptt_close_unconfirmed")
        val pending = checkNotNull(pendingTransition)
        pendingTransition = null
        try {
            applyTransition(pending.event, pending.onComplete)
        } finally {
            closingSockets = false
        }
    }

    private fun stopWorkers() {
        audioExecutor.shutdownNow()
        txExecutor.shutdownNow()
        ptt.shutdown()
        controlExecutor.shutdown()
    }

    private fun awaitWorkersTermination() {
        var interrupted = false
        while (!audioExecutor.isTerminated || !txExecutor.isTerminated) {
            try {
                if (!audioExecutor.isTerminated) {
                    if (!audioExecutor.awaitTermination(CLOSE_WAIT_SLICE_MILLIS, TimeUnit.MILLISECONDS)) {
                        audioExecutor.shutdownNow()
                    }
                }
                if (!txExecutor.isTerminated) {
                    if (!txExecutor.awaitTermination(CLOSE_WAIT_SLICE_MILLIS, TimeUnit.MILLISECONDS)) {
                        txExecutor.shutdownNow()
                    }
                }
            } catch (_: InterruptedException) {
                interrupted = true
                audioExecutor.shutdownNow()
                txExecutor.shutdownNow()
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun finishClose() {
        val closeCallbacks = synchronized(closeMonitor) {
            check(closePhase.compareAndSet(ClosePhase.CLOSING, ClosePhase.CLOSED))
            pendingCloseCallbacks.toList().also { pendingCloseCallbacks.clear() }
        }
        AppLog.i(LOG_TAG, "session_closed")
        txExecutor.shutdownNow()
        closeCallbacks.forEach { runCatching(it) }
    }

    private companion object {
        const val LOG_TAG = "IC705.SESSION"
        const val CLOSE_WAIT_SLICE_MILLIS = 2_000L
        const val PTT_CLOSE_WAIT_MILLIS = 3_500L
    }
}
