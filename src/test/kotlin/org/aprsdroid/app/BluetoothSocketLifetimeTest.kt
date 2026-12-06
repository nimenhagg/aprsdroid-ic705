package org.aprsdroid.app

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothSocketLifetimeTest {
    @Test
    fun cancellationClosesSocketWhileClientIsConnecting() {
        assertCancellationUnblocks { sockets, connecting ->
            sockets.track(connecting).awaitClose()
        }
    }

    @Test
    fun cancellationClosesListenerWhileServerIsWaiting() {
        assertCancellationUnblocks { sockets, listener ->
            sockets.track(listener).awaitClose()
        }
    }

    @Test
    fun acceptedSocketThatArrivesAfterCancellationIsClosed() {
        val sockets = BluetoothSocketLifetime { throw AssertionError(it) }
        val listener = BlockingSocket()
        val accepted = BlockingSocket()
        sockets.track(listener)
        sockets.cancel()

        assertThrows(IOException::class.java) { sockets.track(accepted) }
        sockets.release(listener)
        assertEquals(1, listener.closeCount)
        assertEquals(1, accepted.closeCount)
    }

    @Test
    fun reconnectAttemptCannotRegisterSocketAfterStop() {
        val sockets = BluetoothSocketLifetime { throw AssertionError(it) }
        val oldSocket = sockets.track(BlockingSocket())
        sockets.release(oldSocket)
        sockets.cancel()

        val retry = BlockingSocket()
        assertThrows(IOException::class.java) { sockets.track(retry) }
        assertEquals(1, oldSocket.closeCount)
        assertEquals(1, retry.closeCount)

        val nextWorker = BluetoothSocketLifetime { throw AssertionError(it) }
        val newSocket = nextWorker.track(BlockingSocket())
        assertEquals(0, newSocket.closeCount)
        nextWorker.cancel()
        assertEquals(1, newSocket.closeCount)
    }

    private fun assertCancellationUnblocks(block: (BluetoothSocketLifetime, BlockingSocket) -> Unit) {
        val sockets = BluetoothSocketLifetime { throw AssertionError(it) }
        val socket = BlockingSocket()
        val finished = CountDownLatch(1)
        val worker = Thread {
            block(sockets, socket)
            finished.countDown()
        }.apply { isDaemon = true }
        worker.start()
        try {
            assertTrue(socket.waiting.await(2, TimeUnit.SECONDS))
            sockets.cancel()
            assertTrue(finished.await(2, TimeUnit.SECONDS))
            assertEquals(1, socket.closeCount)
        } finally {
            sockets.cancel()
        }
    }

    private class BlockingSocket : Closeable {
        val waiting = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        var closeCount = 0
            private set

        fun awaitClose() {
            waiting.countDown()
            check(closed.await(2, TimeUnit.SECONDS)) { "Socket was never closed" }
        }

        override fun close() {
            closeCount++
            closed.countDown()
        }
    }
}
