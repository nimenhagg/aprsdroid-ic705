package org.aprsdroid.app

import java.io.Closeable
import java.io.IOException

/** Owns both the listening socket and the socket returned by accept, including during cancellation. */
internal class BluetoothSocketLifetime(private val onCloseFailure: (IOException) -> Unit) {
    private val openSockets = mutableSetOf<Closeable>()

    @Volatile
    var isCancelled = false
        private set

    fun <T : Closeable> track(socket: T): T {
        synchronized(this) {
            if (!isCancelled) {
                openSockets.add(socket)
                return socket
            }
        }
        close(socket)
        throw IOException("Bluetooth connection cancelled")
    }

    fun release(socket: Closeable) {
        if (synchronized(this) { openSockets.remove(socket) }) close(socket)
    }

    fun cancel() {
        val sockets = synchronized(this) {
            isCancelled = true
            openSockets.toList().also { openSockets.clear() }
        }
        sockets.forEach(::close)
    }

    private fun close(socket: Closeable) {
        try {
            socket.close()
        } catch (e: IOException) {
            onCloseFailure(e)
        }
    }
}
