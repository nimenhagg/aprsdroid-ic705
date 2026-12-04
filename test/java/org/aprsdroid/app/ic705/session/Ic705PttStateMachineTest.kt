// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.aprsdroid.app.awaitUntil
import org.junit.Test

class Ic705PttStateMachineTest {

    private class FakePttActions : Ic705PttActions {
        val sentCivFrames: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())
        val sentAudioDatagrams = mutableListOf<ByteArray>()
        val stateHistory = mutableListOf<Ic705PttState>()
        val civSendAttempts = AtomicInteger(0)
        val remainingCivFailures = AtomicInteger(0)

        override fun sendCivFrame(frame: ByteArray) {
            civSendAttempts.incrementAndGet()
            while (true) {
                val remaining = remainingCivFailures.get()
                if (remaining <= 0) break
                if (remainingCivFailures.compareAndSet(remaining, remaining - 1)) {
                    throw IllegalStateException("simulated socket failure")
                }
            }
            sentCivFrames.add(frame.copyOf())
        }

        override fun sendAudioDatagram(datagram: ByteArray) {
            sentAudioDatagrams.add(datagram.copyOf())
        }

        override fun onStateChanged(state: Ic705PttState) {
            stateHistory.add(state)
        }
    }

    private fun waitUntil(timeoutMs: Long = 1_000L, condition: () -> Boolean) {
        awaitUntil(timeoutMs, condition)
        assertTrue("condition was not met within ${timeoutMs}ms", condition())
    }

    private fun ackFrame(radioAddress: Int = 0xa4, controllerAddress: Int = 0xe0): ByteArray =
        byteArrayOf(0xfe.toByte(), 0xfe.toByte(), controllerAddress.toByte(), radioAddress.toByte(), 0xfb.toByte(), 0xfd.toByte())

    private fun nakFrame(radioAddress: Int = 0xa4, controllerAddress: Int = 0xe0): ByteArray =
        byteArrayOf(0xfe.toByte(), 0xfe.toByte(), controllerAddress.toByte(), radioAddress.toByte(), 0xfa.toByte(), 0xfd.toByte())

    private fun pttStatusFrame(
        transmitting: Boolean,
        radioAddress: Int = 0xa4,
        controllerAddress: Int = 0xe0,
    ): ByteArray =
        byteArrayOf(
            0xfe.toByte(),
            0xfe.toByte(),
            controllerAddress.toByte(),
            radioAddress.toByte(),
            0x1c.toByte(),
            0x00.toByte(),
            if (transmitting) 0x01.toByte() else 0x00.toByte(),
            0xfd.toByte(),
        )

    /**
     * Answers PTT OFF attempts the way a real radio does: every attempt is
     * acknowledged and, when the coordinator asks for a readback, reports RX.
     *
     * ACK and readback can race the short retry timer in these tests. Keep
     * answering until the coordinator confirms release on its own.
     */
    private fun acknowledgeRelease(sm: Ic705PttStateMachine, timeoutMs: Long = 2_000L) {
        awaitUntil(timeoutMs) {
            sm.onCivReceived(ackFrame())
            if (sm.state != Ic705PttState.RX_IDLE) {
                sm.onCivReceived(pttStatusFrame(transmitting = false))
            }
            sm.state == Ic705PttState.RX_IDLE
        }
        assertEquals("radio release was not confirmed within ${timeoutMs}ms", Ic705PttState.RX_IDLE, sm.state)
    }

    @Test
    fun successfulTransmissionLifecycle() {
        val actions = FakePttActions()
        val sm = Ic705PttStateMachine(actions)
        assertEquals(Ic705PttState.RX_IDLE, sm.state)
        assertFalse(sm.isTransmitting)
        assertFalse(sm.canStreamAudio)
        assertFalse(sm.isRadioPttOn)
        assertTrue(sm.beginTransmission())
        assertEquals(Ic705PttState.TX_STREAMING, sm.state)
        assertTrue(sm.isTransmitting)
        assertTrue(sm.canStreamAudio)
        assertTrue(sm.isRadioPttOn)
        assertEquals(1, actions.sentCivFrames.size)
        assertEquals(0x01.toByte(), actions.sentCivFrames[0][6])
        sm.onCivReceived(ackFrame())
        assertTrue(sm.onAudioStreamingFinished())
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertTrue(sm.isTransmitting)
        assertFalse(sm.canStreamAudio)
        sm.finishTransmission()
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertTrue(sm.isRadioPttOn)
        acknowledgeRelease(sm)
        assertEquals(Ic705PttState.RX_IDLE, sm.state)
        assertFalse(sm.isTransmitting)
        assertFalse(sm.canStreamAudio)
        assertFalse(sm.isRadioPttOn)
        assertEquals(2, actions.sentCivFrames.size)
        assertEquals(0x00.toByte(), actions.sentCivFrames[1][6])
    }

    @Test
    fun radioNakForcesRelease() {
        val actions = FakePttActions()
        val sm = Ic705PttStateMachine(actions)
        assertTrue(sm.beginTransmission())
        sm.onCivReceived(nakFrame())
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertTrue(sm.isRadioPttOn)
        acknowledgeRelease(sm)
        assertEquals(Ic705PttState.RX_IDLE, sm.state)
        assertFalse(sm.isRadioPttOn)
    }

    @Test
    fun forceReleaseFromStreamingWaitsForOffAck() {
        val actions = FakePttActions()
        val sm = Ic705PttStateMachine(actions)
        assertTrue(sm.beginTransmission())
        sm.forceRelease("Testing force release")
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertFalse(sm.canStreamAudio)
        assertTrue(sm.isRadioPttOn)
        assertEquals(2, actions.sentCivFrames.size)
        assertEquals(0x00.toByte(), actions.sentCivFrames[1][6])
        acknowledgeRelease(sm)
        assertEquals(Ic705PttState.RX_IDLE, sm.state)
        assertFalse(sm.isRadioPttOn)
    }

    @Test
    fun finishDoesNotRestartAlreadyPendingRelease() {
        val actions = FakePttActions()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val sm = Ic705PttStateMachine(
            actions = actions,
            ackTimeoutMs = 1_000L,
            absoluteWatchdogMs = 60_000L,
            watchdogExecutor = watchdog,
        )
        try {
            assertTrue(sm.beginTransmission())
            sm.forceRelease("session recovery")
            assertEquals(2, actions.civSendAttempts.get())
            sm.finishTransmission()
            assertEquals(2, actions.civSendAttempts.get())
            assertEquals(Ic705PttState.DRAINING, sm.state)
            acknowledgeRelease(sm)
            assertEquals(Ic705PttState.RX_IDLE, sm.state)
        } finally {
            watchdog.shutdownNow()
        }
    }

    @Test
    fun shutdownCancelsFutureRetriesWithoutReportingFalseIdle() {
        val actions = FakePttActions()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val sm = Ic705PttStateMachine(
            actions = actions,
            ackTimeoutMs = 20L,
            absoluteWatchdogMs = 40L,
            watchdogExecutor = watchdog,
        )
        try {
            assertTrue(sm.beginTransmission())
            assertTrue(sm.onAudioStreamingFinished())
            sm.finishTransmission()
            val attemptsBeforeShutdown = actions.civSendAttempts.get()
            sm.shutdown()

            assertEquals(attemptsBeforeShutdown + 1, actions.civSendAttempts.get())
            assertEquals(0x00.toByte(), actions.sentCivFrames.last()[6])
            assertTrue(sm.isShutdown)
            assertEquals(Ic705PttState.DRAINING, sm.state)
            assertTrue(sm.isTransmitting)
            assertFalse(sm.canStreamAudio)
            assertTrue(sm.isRadioPttOn)
            assertFalse(sm.beginTransmission())

            java.util.concurrent.CountDownLatch(1).await(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(attemptsBeforeShutdown + 1, actions.civSendAttempts.get())
            assertEquals(Ic705PttState.DRAINING, sm.state)
            assertTrue(sm.isRadioPttOn)
        } finally {
            watchdog.shutdownNow()
        }
    }

    @Test
    fun duplicateBeginTransmissionRejectedWhenAlreadyTransmitting() {
        val actions = FakePttActions()
        val sm = Ic705PttStateMachine(actions)
        assertTrue(sm.beginTransmission())
        assertFalse(sm.beginTransmission())
        assertEquals(1, actions.sentCivFrames.size)
    }

    @Test
    fun failedPttOffKeepsTransmitStateUntilRetrySucceeds() {
        val actions = FakePttActions()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val sm = Ic705PttStateMachine(actions, ackTimeoutMs = 10L, absoluteWatchdogMs = 60_000L, watchdogExecutor = watchdog)
        try {
            assertTrue(sm.beginTransmission())
            assertTrue(sm.onAudioStreamingFinished())
            actions.remainingCivFailures.set(1)
            sm.finishTransmission()
            assertEquals(Ic705PttState.DRAINING, sm.state)
            assertTrue(sm.isRadioPttOn)
            waitUntil { actions.civSendAttempts.get() >= 3 }
            acknowledgeRelease(sm)
            assertEquals(Ic705PttState.RX_IDLE, sm.state)
            assertFalse(sm.isRadioPttOn)
        } finally {
            watchdog.shutdownNow()
        }
    }

    @Test
    fun failedForcedPttOffRetainsAssertedStateAfterRetries() {
        val actions = FakePttActions()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val sm = Ic705PttStateMachine(actions = actions, ackTimeoutMs = 10L, maxReleaseAttempts = 3, watchdogExecutor = watchdog)
        try {
            assertTrue(sm.beginTransmission())
            actions.remainingCivFailures.set(3)
            sm.forceRelease("test failure cleanup")
            waitUntil { actions.civSendAttempts.get() >= 4 }
            assertEquals(Ic705PttState.DRAINING, sm.state)
            assertTrue(sm.isTransmitting)
            assertTrue(sm.isRadioPttOn)
        } finally {
            watchdog.shutdownNow()
        }
    }

    @Test
    fun pttOffRetriesInBoundedBurstsAndRecoversAfterLinkReturns() {
        val actions = FakePttActions()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val releaseFailed = CountDownLatch(1)
        val sendsAtFailure = AtomicInteger()
        val sm = Ic705PttStateMachine(
            actions = actions,
            ackTimeoutMs = 25L,
            absoluteWatchdogMs = 500L,
            maxReleaseAttempts = 3,
            watchdogExecutor = watchdog,
            onReleaseFailed = {
                sendsAtFailure.compareAndSet(0, actions.civSendAttempts.get())
                releaseFailed.countDown()
            },
        )
        try {
            assertTrue(sm.beginTransmission())
            actions.remainingCivFailures.set(3)
            sm.finishTransmission()
            assertTrue(releaseFailed.await(2L, TimeUnit.SECONDS))
            assertEquals(4, sendsAtFailure.get())
            assertEquals(Ic705PttState.DRAINING, sm.state)
            assertTrue(sm.isRadioPttOn)
            assertFalse(sm.beginTransmission())

            // The link is back. A watchdog retry must send OFF before any ACK is accepted.
            waitUntil(2_000L) { actions.sentCivFrames.size >= 2 }
            assertEquals(0x00.toByte(), actions.sentCivFrames[1][6])
            acknowledgeRelease(sm)
            assertFalse(sm.isRadioPttOn)
        } finally {
            sm.shutdown()
            watchdog.shutdownNow()
        }
    }

    @Test
    fun missingOffAckNeverReportsFalseIdle() {
        val actions = FakePttActions()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val releaseFailures = AtomicInteger()
        val sm = Ic705PttStateMachine(
            actions = actions,
            ackTimeoutMs = 10L,
            absoluteWatchdogMs = 60_000L,
            maxReleaseAttempts = 3,
            watchdogExecutor = watchdog,
            onReleaseFailed = { releaseFailures.incrementAndGet() },
        )
        try {
            assertTrue(sm.beginTransmission())
            assertTrue(sm.onAudioStreamingFinished())
            sm.finishTransmission()
            waitUntil { releaseFailures.get() == 1 }
            assertEquals(4, actions.civSendAttempts.get())
            assertEquals(Ic705PttState.DRAINING, sm.state)
            assertTrue(sm.isTransmitting)
            assertTrue(sm.isRadioPttOn)
            assertEquals(1, releaseFailures.get())
        } finally {
            watchdog.shutdownNow()
        }
    }

    @Test
    fun delayedOnAckCannotMasqueradeAsOffAck() {
        val actions = FakePttActions()
        val sm = Ic705PttStateMachine(actions)

        assertTrue(sm.beginTransmission())
        sm.finishTransmission()
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertEquals(2, actions.sentCivFrames.size)
        assertEquals(0x00.toByte(), actions.sentCivFrames[1][6])

        // The first ACK can still belong to the earlier PTT ON command.
        sm.onCivReceived(ackFrame())
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertTrue(sm.isRadioPttOn)
        assertEquals(3, actions.sentCivFrames.size)
        assertEquals(0x1c.toByte(), actions.sentCivFrames[2][4])
        assertEquals(0x00.toByte(), actions.sentCivFrames[2][5])
        assertEquals(7, actions.sentCivFrames[2].size)

        // If readback still says TX, retry PTT OFF instead of reporting false RX.
        sm.onCivReceived(pttStatusFrame(transmitting = true))
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertTrue(sm.isRadioPttOn)
        assertEquals(4, actions.sentCivFrames.size)
        assertEquals(0x00.toByte(), actions.sentCivFrames[3][6])

        sm.onCivReceived(ackFrame())
        assertEquals(Ic705PttState.DRAINING, sm.state)
        assertEquals(5, actions.sentCivFrames.size)
        sm.onCivReceived(pttStatusFrame(transmitting = false))
        assertEquals(Ic705PttState.RX_IDLE, sm.state)
        assertFalse(sm.isRadioPttOn)
    }

    @Test
    fun offNakTriggersImmediateRetry() {
        val actions = FakePttActions()
        val sm = Ic705PttStateMachine(actions)
        assertTrue(sm.beginTransmission())
        sm.onCivReceived(ackFrame())
        assertTrue(sm.onAudioStreamingFinished())
        sm.finishTransmission()
        sm.onCivReceived(nakFrame())
        assertEquals(3, actions.sentCivFrames.size)
        assertEquals(Ic705PttState.DRAINING, sm.state)
        acknowledgeRelease(sm)
        assertEquals(Ic705PttState.RX_IDLE, sm.state)
        assertFalse(sm.isRadioPttOn)
    }
}
