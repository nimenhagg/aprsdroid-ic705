package org.aprsdroid.app

import org.aprsdroid.app.ui.navigation.MainRoutes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HubRouteRefreshTest {

    @Test
    fun resolvesStationsRoute() {
        assertEquals(HubRefreshTarget.STATIONS, resolveRouteRefreshTarget(MainRoutes.STATIONS))
    }

    @Test
    fun resolvesMapRoute() {
        assertEquals(HubRefreshTarget.MAP, resolveRouteRefreshTarget(MainRoutes.MAP))
    }

    @Test
    fun resolvesMessagesRoute() {
        assertEquals(HubRefreshTarget.MESSAGES, resolveRouteRefreshTarget(MainRoutes.MESSAGES))
    }

    @Test
    fun resolvesPacketsRoute() {
        assertEquals(HubRefreshTarget.PACKETS, resolveRouteRefreshTarget(MainRoutes.PACKETS))
    }

    @Test
    fun normalizesStartDestinations() {
        assertEquals(MainRoutes.MAP, MainRoutes.normalizeStartDestination(MainRoutes.MAP))
        assertEquals(MainRoutes.MESSAGES, MainRoutes.normalizeStartDestination(MainRoutes.MESSAGES))
        assertEquals(MainRoutes.PACKETS, MainRoutes.normalizeStartDestination(MainRoutes.PACKETS))
        assertEquals(MainRoutes.STATIONS, MainRoutes.normalizeStartDestination(MainRoutes.STATIONS))
        assertEquals(MainRoutes.STATIONS, MainRoutes.normalizeStartDestination(null))
        assertEquals(MainRoutes.STATIONS, MainRoutes.normalizeStartDestination("unknown"))
    }

    @Test
    fun identifiesTopLevelRoutes() {
        assertTrue(MainRoutes.isTopLevel(MainRoutes.STATIONS))
        assertTrue(MainRoutes.isTopLevel(MainRoutes.MAP))
        assertTrue(MainRoutes.isTopLevel(MainRoutes.MESSAGES))
        assertTrue(MainRoutes.isTopLevel(MainRoutes.PACKETS))
        assertFalse(MainRoutes.isTopLevel(null))
        assertFalse(MainRoutes.isTopLevel("detail"))
    }

    @Test
    fun unhandledRouteThrowsIllegalStateException() {
        try {
            resolveRouteRefreshTarget("unknown_unregistered_route")
            fail("Expected IllegalStateException for unhandled route")
        } catch (e: IllegalStateException) {
            assertEquals("unhandled route: unknown_unregistered_route", e.message)
        }
    }
}
