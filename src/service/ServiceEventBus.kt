package org.aprsdroid.app.service

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import org.aprsdroid.app.AprsPacket
import org.aprsdroid.app.notification.ServiceLiveStatus

data class AprsPacketEvent(
    val callsign: String,
    val type: Int,
    val source: String,
    val packet: String,
    val timestamp: Long = System.currentTimeMillis(),
)

data class AprsMessageEvent(
    val destination: String,
    val sender: String = "",
    val body: String,
    val isOutgoing: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
)

/**
 * Reactive event hub decoupling background APRS services and ViewModels/UI.
 * Eliminates reliance on untyped Android BroadcastReceivers for intra-app communication.
 */
open class ServiceEventBus {

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    private val _linkError = MutableStateFlow(0)
    val linkError: StateFlow<Int> = _linkError.asStateFlow()

    private val _liveStatus = MutableStateFlow<ServiceLiveStatus?>(null)
    val liveStatus: StateFlow<ServiceLiveStatus?> = _liveStatus.asStateFlow()

    private val packets = DataInvalidations<AprsPacketEvent>()
    val packetVersion: StateFlow<Long> = packets.version

    private val messages = DataInvalidations<Pair<String, String>?>()
    val messageVersion: StateFlow<Long> = messages.version

    fun stationChanges(callsign: String): Flow<Long> {
        val baseTarget = callsign.substringBefore('-')
        return packets.matching { event ->
            event.callsign.isEmpty() || event.callsign.startsWith(baseTarget, ignoreCase = true)
        }
    }

    fun conversationChanges(callsign: String): Flow<Long> = messages.matching { event ->
        event == null || AprsPacket.sameMessageCallsign(event.first, callsign) ||
            AprsPacket.sameMessageCallsign(event.second, callsign)
    }

    fun updateServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
    }

    fun updateLinkStatus(linkError: Int) {
        _linkError.value = linkError
    }

    fun updateLiveStatus(status: ServiceLiveStatus?) {
        _liveStatus.value = status
    }

    fun postPacketEvent(event: AprsPacketEvent) {
        packets.invalidate(event)
    }

    fun postMessageEvent(event: AprsMessageEvent) {
        messages.invalidate(event.destination to event.sender)
    }

    fun invalidateConversation(callsign: String) {
        messages.invalidate(callsign to "")
    }

    fun invalidateAllConversations() {
        messages.invalidate(null)
    }

    companion object : ServiceEventBus()
}

/** Keep the latest revision for each active query, with no per-callsign history. */
private class DataInvalidations<Event> {
    private val all = MutableStateFlow(0L)
    val version: StateFlow<Long> = all.asStateFlow()
    private val observers = mutableSetOf<Observer<Event>>()

    private class Observer<Event>(val matches: (Event) -> Boolean) {
        val version = MutableStateFlow(0L)
    }

    fun matching(matches: (Event) -> Boolean): Flow<Long> = flow {
        val observer = Observer(matches)
        synchronized(observers) { observers.add(observer) }
        try {
            // The initial emission queries persisted data even if no observer was active at write time.
            emitAll(observer.version)
        } finally {
            synchronized(observers) { observers.remove(observer) }
        }
    }

    fun invalidate(event: Event) {
        val targets = synchronized(observers) { observers.toList() }
        all.update { it + 1 }
        for (observer in targets) {
            if (observer.matches(event)) observer.version.update { it + 1 }
        }
    }
}
