package org.aprsdroid.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import net.ab0oo.aprs.parser.APRSPacket
import java.util.UUID

class BluetoothTnc(
    private val service: AprsService,
    prefs: PrefsWrapper,
) : AprsBackend(prefs) {

    companion object {
        private const val TAG = "APRSdroid.Bluetooth"
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private const val RECONNECT_DELAY_MS = 3_000L
    }

    private val btClient = prefs.getBoolean("bt.client", true)
    private val tncmac = prefs.getString("bt.mac", "").trim().takeIf { it.isNotEmpty() }
    private val tncchannel = prefs.getStringInt("bt.channel", -1)

    @Volatile
    private var connection: BtSocketThread? = null

    @Synchronized
    @SuppressLint("MissingPermission")
    override fun start(): Boolean {
        if (connection != null) return false
        try {
            val manager = service.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = manager?.adapter ?: @Suppress("DEPRECATION") BluetoothAdapter.getDefaultAdapter()
            when {
                adapter == null -> service.postAbort(service.getString(R.string.bt_error_unsupported))
                !adapter.isEnabled -> service.postAbort(service.getString(R.string.bt_error_disabled))
                btClient && tncmac == null -> service.postAbort(service.getString(R.string.bt_error_no_tnc))
                else -> {
                    val device = if (btClient) tncmac?.let(adapter::getRemoteDevice) else null
                    val worker = BtSocketThread(adapter, device)
                    connection = worker
                    worker.start()
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Bluetooth permission denied", e)
            service.postAbort(service.getString(R.string.bt_error_connect, tncmac ?: "TNC"))
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid Bluetooth device address", e)
            service.postAbort(service.getString(R.string.bt_error_connect, tncmac ?: "TNC"))
        }
        return false
    }

    override fun update(packet: APRSPacket): String =
        connection?.send(packet) ?: "Bluetooth disconnected"

    override fun stop() {
        val worker = synchronized(this) {
            val current = connection
            connection = null
            current
        } ?: return
        worker.cancel()
    }

    private inner class BtSocketThread(
        private val adapter: BluetoothAdapter,
        private val device: BluetoothDevice?,
    ) : Thread("APRSdroid Bluetooth connection") {

        private val sockets = BluetoothSocketLifetime { error ->
            Log.w(TAG, "Failed to close Bluetooth socket", error)
        }

        @Volatile
        private var link: Link? = null

        private fun postIfCurrent(action: () -> Unit) {
            service.handler.post {
                if (connection === this && !sockets.isCancelled) action()
            }
        }

        private fun log(id: Int, vararg args: Any) {
            postIfCurrent {
                service.postAddPost(
                    StorageDatabase.Companion.Post.TYPE_INFO, R.string.post_info, service.getString(id, *args),
                )
            }
        }

        @SuppressLint("MissingPermission")
        private fun openSocket(): BluetoothSocket {
            val remote = device
            if (remote == null) {
                log(R.string.bt_awaiting)
                val listener = sockets.track(adapter.listenUsingRfcommWithServiceRecord("SPP", SPP))
                return try {
                    sockets.track(listener.accept(-1)).also { accepted ->
                        val peer = accepted.remoteDevice
                        log(R.string.bt_client_connected, peer.name ?: peer.address)
                    }
                } finally {
                    sockets.release(listener)
                }
            }

            val socket = if (tncchannel == -1) {
                log(R.string.bt_connecting_to_spp, tncmac.orEmpty())
                remote.createRfcommSocketToServiceRecord(SPP)
            } else {
                log(R.string.bt_connecting_to_channel, tncmac.orEmpty(), tncchannel)
                val method = remote.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                method.invoke(remote, tncchannel) as BluetoothSocket
            }
            sockets.track(socket)
            try {
                socket.connect()
                return socket
            } catch (e: Exception) {
                sockets.release(socket)
                throw e
            }
        }

        override fun run() {
            var reconnect = false
            try {
                while (!sockets.isCancelled) {
                    if (reconnect) {
                        log(R.string.bt_reconnecting)
                        if (!sockets.awaitReconnect(RECONNECT_DELAY_MS)) return
                    }
                    if (sockets.isCancelled) return

                    try {
                        val socket = openSocket()
                        try {
                            if (sockets.isCancelled) return
                            val proto = AprsBackend.instanciateProto(service, socket.inputStream, socket.outputStream)
                            link = Link(socket, proto)
                            try {
                                log(R.string.bt_connected)
                                if (reconnect) {
                                    postIfCurrent { service.postLinkOn(R.string.p_link_bt) }
                                } else {
                                    postIfCurrent { service.onPosterStarted() }
                                }
                                reconnect = true

                                while (!sockets.isCancelled) {
                                    val line = proto.readPacket()
                                    if (!sockets.isCancelled) service.postSubmit(line)
                                }
                            } finally {
                                link = null
                                proto.stop()
                            }
                        } finally {
                            sockets.release(socket)
                        }
                    } catch (e: Exception) {
                        if (sockets.isCancelled) return
                        Log.w(TAG, "Bluetooth TNC connection failed", e)
                        if (!reconnect || e is SecurityException || e is IllegalArgumentException) {
                            postIfCurrent {
                                service.postAbort(service.getString(R.string.bt_error_connect, tncmac ?: "TNC"))
                            }
                            return
                        }
                        postIfCurrent {
                            if (AprsService.link_error != R.string.p_link_bt) {
                                service.postLinkOff(R.string.p_link_bt)
                            }
                        }
                    }
                }
            } catch (_: InterruptedException) {
                interrupt()
            }
        }

        fun send(packet: APRSPacket): String {
            val active = link ?: return "Bluetooth disconnected"
            if (sockets.isCancelled) return "Bluetooth disconnected"
            return try {
                active.proto.writePacket(packet)
                "Bluetooth OK"
            } catch (e: Exception) {
                if (!sockets.isCancelled) Log.w(TAG, "Failed to write to Bluetooth TNC", e)
                sockets.release(active.socket)
                "Bluetooth disconnected"
            }
        }

        fun cancel() {
            sockets.cancel()
            interrupt()
        }
    }

    private data class Link(val socket: BluetoothSocket, val proto: TncProto)
}
