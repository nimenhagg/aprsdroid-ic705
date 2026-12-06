// SPDX-License-Identifier: GPL-2.0-or-later
// See LICENSING.md: this file is additionally available under GPL-2.0-or-later.

package org.aprsdroid.app.ic705.session

import android.util.Log
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicLong
import org.aprsdroid.app.ic705.transport.Ic705ChannelRole

/** Tracks receive deadlines and stream recovery attempts on the control executor. */
internal class Ic705SessionStreamWatchdog(
    private val timing: Ic705RxSessionTiming,
    private val monotonicMillis: () -> Long,
    private val lastReceiveClock: (Ic705ChannelRole) -> AtomicLong?,
    private val context: () -> String,
    private val pauseStream: (Ic705ChannelRole) -> Unit,
    private val rediscoverStream: (Ic705ChannelRole) -> Unit,
    private val resumeStream: (Ic705ChannelRole) -> Unit,
    private val reportRecovery: (Ic705StreamRecoveryEvent) -> Unit,
    private val escalate: (Ic705ChannelRole) -> Unit,
) {
    private data class Recovery(
        val attempt: Int,
        val baselineRxMillis: Long,
        val deadlineMillis: Long,
    )

    private val recoveries = EnumMap<Ic705ChannelRole, Recovery>(Ic705ChannelRole::class.java)

    @Volatile
    private var audioGraceUntilMillis = 0L

    /** A PTT state transition may come from outside the control executor. */
    fun onPttIdle() {
        audioGraceUntilMillis = monotonicMillis() + timing.audioPostTxGraceMillis
    }

    fun clearRecoveries() {
        recoveries.clear()
    }

    fun tick(ptt: Ic705PttStateMachine) {
        val now = monotonicMillis()
        val pttPossiblyAsserted = ptt.isTransmitting
        for (role in ROLE_ORDER) {
            val receiveClock = lastReceiveClock(role) ?: continue
            if (
                role == Ic705ChannelRole.AUDIO &&
                shouldSuppressIc705AudioWatchdog(pttPossiblyAsserted, now, audioGraceUntilMillis)
            ) {
                continue
            }

            val lastRx = receiveClock.get()
            val age = (now - lastRx).coerceAtLeast(0L)
            val timeout = ic705ChannelWatchdogTimeoutMillis(timing, role)
            val recovery = recoveries[role]
            val decision = ic705StreamWatchdogDecision(
                role = role,
                lastRxMillis = lastRx,
                ageMillis = age,
                timeoutMillis = timeout,
                pttPossiblyAsserted = pttPossiblyAsserted,
                activeRecoveryAttempt = recovery?.attempt,
                activeRecoveryBaselineRxMillis = recovery?.baselineRxMillis,
                recoveryDeadlineReached = recovery?.let { now >= it.deadlineMillis } ?: false,
                maxSoftRecoveryAttempts = timing.streamRecoveryAttempts,
            )
            when (decision) {
                Ic705WatchdogDecision.SOFT_RECOVERY_SUCCEEDED -> {
                    val attempt = checkNotNull(recovery).attempt
                    recoveries.remove(role)
                    resumeStream(role)
                    Log.i(TAG, "soft recovery succeeded role=$role attempt=${attempt} age=${age}ms")
                    reportRecovery(Ic705StreamRecoveryEvent(role, Ic705StreamRecoveryOutcome.SUCCEEDED, attempt, age))
                }

                Ic705WatchdogDecision.HEALTHY,
                Ic705WatchdogDecision.WAIT_FOR_SOFT_RECOVERY -> Unit

                Ic705WatchdogDecision.START_SOFT_RECOVERY,
                Ic705WatchdogDecision.RETRY_SOFT_RECOVERY -> {
                    val attempt = (recovery?.attempt ?: 0) + 1
                    require(role != Ic705ChannelRole.CONTROL)
                    recoveries[role] = Recovery(attempt, receiveClock.get(), now + timing.streamRecoveryResponseMillis)
                    pauseStream(role)
                    Log.w(TAG, "soft recovery start role=$role attempt=$attempt age=${age}ms ${context()}")
                    reportRecovery(Ic705StreamRecoveryEvent(role, Ic705StreamRecoveryOutcome.STARTED, attempt, age))
                    rediscoverStream(role)
                    return
                }

                Ic705WatchdogDecision.ESCALATE -> {
                    val attempt = recovery?.attempt ?: 0
                    recoveries.remove(role)
                    Log.w(
                        TAG,
                        "watchdog escalation role=$role age=${age}ms timeout=${timeout}ms " +
                            "softAttempts=$attempt ptt=${ptt.state} ${context()}",
                    )
                    if (role != Ic705ChannelRole.CONTROL) {
                        reportRecovery(Ic705StreamRecoveryEvent(role, Ic705StreamRecoveryOutcome.ESCALATED, attempt, age))
                    }
                    escalate(role)
                    return
                }
            }
        }
    }

    private companion object {
        const val TAG = "Ic705RxSession"
        val ROLE_ORDER = arrayOf(Ic705ChannelRole.CONTROL, Ic705ChannelRole.CIV, Ic705ChannelRole.AUDIO)
    }
}
