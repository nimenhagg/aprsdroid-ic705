package org.aprsdroid.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundServiceStartTest {
    @Test
    fun primarySuccessStartsBackendWithoutFallback() {
        val events = mutableListOf<String>()
        val started = promoteToForeground(
            start = { fallback -> events.add("promote:$fallback") },
            onFailure = { _, error -> throw AssertionError(error) },
            onStarted = { events.add("backend") },
        )

        assertTrue(started)
        assertEquals(listOf("promote:false", "backend"), events)
    }

    @Test
    fun fallbackSuccessStartsBackendOnce() {
        val events = mutableListOf<String>()
        val started = promoteToForeground(
            start = { fallback ->
                events.add("promote:$fallback")
                if (!fallback) throw SecurityException("primary type")
            },
            onFailure = { fallback, _ -> events.add("failure:$fallback") },
            onStarted = { events.add("backend") },
        )

        assertTrue(started)
        assertEquals(listOf("promote:false", "failure:false", "promote:true", "backend"), events)
    }

    @Test
    fun doubleFailureDoesNotStartBackend() {
        val failures = mutableListOf<Pair<Boolean, String?>>()
        var starts = 0
        val started = promoteToForeground(
            start = { fallback -> throw SecurityException(if (fallback) "fallback" else "primary") },
            onFailure = { fallback, error -> failures.add(fallback to error.message) },
            onStarted = { starts++ },
        )

        assertFalse(started)
        assertEquals(listOf(false to "primary", true to "fallback"), failures)
        assertEquals(0, starts)
    }
}
