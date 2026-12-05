package org.aprsdroid.app.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ServiceEventBusTest {

    @Before
    fun setUp() {
        ServiceEventBus.updateServiceRunning(false)
        ServiceEventBus.updateLinkStatus(0)
        ServiceEventBus.updateLiveStatus(null)
    }

    @Test
    fun serviceRuntimeStateUpdatesEventBusCorrectly() {
        var running = false
        var linkError = 0

        val runtimeState = ServiceRuntimeState(
            readRunning = { running },
            writeRunning = { running = it },
            readLinkError = { linkError },
            writeLinkError = { linkError = it },
        )

        assertFalse(ServiceEventBus.isServiceRunning.value)
        assertEquals(0, ServiceEventBus.linkError.value)

        runtimeState.markStarted()
        assertTrue(running)
        assertTrue(ServiceEventBus.isServiceRunning.value)

        runtimeState.markLinkOff(42)
        assertEquals(42, linkError)
        assertEquals(42, ServiceEventBus.linkError.value)

        runtimeState.markLinkOn()
        assertEquals(0, linkError)
        assertEquals(0, ServiceEventBus.linkError.value)

        runtimeState.markStopped()
        assertFalse(running)
        assertFalse(ServiceEventBus.isServiceRunning.value)
        assertEquals(0, ServiceEventBus.linkError.value)
        assertNull(ServiceEventBus.liveStatus.value)
    }

    @Test
    fun slowSubscribersReceiveFinalGlobalAndMatchingVersions() = runTest {
        val bus = ServiceEventBus()
        val station = mutableListOf<Long>()
        val chat = mutableListOf<Long>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bus.stationChanges("BI1AXX-2").collect {
                station.add(it)
                if (it == 0L) delay(1_000)
            }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            bus.conversationChanges("BI1AXX-0").collect {
                chat.add(it)
                if (it == 0L) delay(1_000)
            }
        }

        repeat(100) {
            bus.postPacketEvent(AprsPacketEvent("OTHER", 0, "", ""))
            bus.invalidateConversation("BI1AXX-1")
        }
        bus.postPacketEvent(AprsPacketEvent("bi1axx-3", 0, "", ""))
        bus.postMessageEvent(AprsMessageEvent("LOCAL", "bi1axx", "", false))
        bus.postPacketEvent(AprsPacketEvent("OTHER", 0, "", ""))
        bus.invalidateConversation("OTHER")
        testScheduler.advanceTimeBy(1_001)

        assertEquals(102L, bus.packetVersion.value)
        assertEquals(102L, bus.messageVersion.value)
        assertEquals(listOf(0L, 1L), station)
        assertEquals(listOf(0L, 1L), chat)
    }
}
