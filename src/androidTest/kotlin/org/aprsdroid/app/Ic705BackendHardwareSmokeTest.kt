package org.aprsdroid.app

import android.net.wifi.WifiManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.net.DatagramSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import net.ab0oo.aprs.parser.APRSPacket
import net.ab0oo.aprs.parser.MessagePacket
import org.aprsdroid.app.diagnostic.AppLog
import org.aprsdroid.app.ic705.android.Ic705AndroidSocketFactoryProvider
import org.aprsdroid.app.ic705.backend.Ic705BackendPrefs
import org.aprsdroid.app.ic705.backend.Ic705BackendService
import org.aprsdroid.app.ic705.backend.Ic705WifiBackendController
import org.aprsdroid.app.ic705.session.Ic705RxSession
import org.aprsdroid.app.ic705.transport.Ic705DatagramSocketFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in IC-705 bench checks. Transmit requires a separate explicit test argument. */
class Ic705BackendHardwareSmokeTest {
    @Test
    fun receivesAgainAfterImmediateBackendReplacement() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val radio = radioPrefs()
        class Receiver : Ic705BackendService {
            private val settled = CountDownLatch(1)
            private val error = AtomicReference<String>()
            override fun postPosterStarted() = settled.countDown()
            override fun postAbort(message: String) {
                error.set(message)
                settled.countDown()
            }
            override fun postSubmit(text: String) = Unit
            override fun getString(resId: Int) = context.getString(resId)
            fun awaitReceiving() {
                assertTrue("IC-705 did not enter RECEIVING within 25 seconds", settled.await(25, TimeUnit.SECONDS))
                assertNull("Backend aborted", error.get())
            }
        }
        val first = Receiver()
        val second = Receiver()
        val original = Ic705WifiBackendController.createDefault(first, radio, context)
        val replacement = Ic705WifiBackendController.createDefault(second, radio, context)
        try {
            original.start()
            first.awaitReceiving()
            original.stop()
            replacement.start()
            second.awaitReceiving()
        } finally {
            original.stop()
            replacement.stop()
        }
    }
    @Test
    fun recoversAfterReceiveTransportIsInterrupted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val radio = radioPrefs()
        val links = LinkedBlockingQueue<String>()
        val sockets = CopyOnWriteArrayList<DatagramSocket>()
        val routeAvailable = AtomicBoolean(true)
        val service = object : Ic705BackendService {
            override fun postPosterStarted() = Unit
            override fun postLinkOn(link: Int) { links.add("UP") }
            override fun postLinkOff(link: Int) { links.add("DOWN") }
            override fun postAbort(message: String) { links.add("ABORT: $message") }
            override fun postSubmit(text: String) = Unit
            override fun getString(resId: Int) = context.getString(resId)
        }
        val controller = Ic705WifiBackendController(
            service = service,
            prefs = radio,
            sdkAtLeast = { true },
            socketFactoryProvider = {
                if (!routeAvailable.get()) null else {
                    Ic705AndroidSocketFactoryProvider.forCurrentWifi(context)?.let { wifi ->
                        Ic705DatagramSocketFactory { address -> wifi.create(address).also { sockets.add(it) } }
                    }
                }
            },
            sessionFactory = { config, sink, callbacks, wifi -> Ic705RxSession(config, sink, callbacks, wifi) },
            fixedPortReuseCooldownMillis = 2_000,
        )
        try {
            controller.start()
            assertEquals("Initial real radio link", "UP", links.poll(25, TimeUnit.SECONDS))
            val originalSockets = sockets.filterNot(DatagramSocket::isClosed)
            assertEquals(3, originalSockets.size)
            routeAvailable.set(false)
            originalSockets.forEach(DatagramSocket::close)
            assertEquals("Transport interruption must take the link down", "DOWN", links.poll(25, TimeUnit.SECONDS))
            routeAvailable.set(true)
            assertEquals("The controller must reconnect to the real radio", "UP", links.poll(100, TimeUnit.SECONDS))
            val recoveredSockets = sockets.filterNot(DatagramSocket::isClosed)
            assertEquals("Reconnect must open three live sockets", 3, recoveredSockets.size)
            assertTrue("Reconnect must open a fresh socket generation", recoveredSockets.none { it in originalSockets })
        } finally {
            controller.stop()
        }
    }

    /** This test interrupts wireless ADB. Run it on-device with an independent Wi-Fi restore timer. */
    @Test
    fun recoversAfterHandsetWifiIsDisabledAndReenabled() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ic705ToggleWifi") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val links = LinkedBlockingQueue<String>()
        val service = object : Ic705BackendService {
            override fun postPosterStarted() = Unit
            override fun postLinkOn(link: Int) { links.add("UP") }
            override fun postLinkOff(link: Int) { links.add("DOWN") }
            override fun postAbort(message: String) { links.add("ABORT: $message") }
            override fun postSubmit(text: String) = Unit
            override fun getString(resId: Int) = context.getString(resId)
        }
        fun setWifi(enabled: Boolean) {
            val action = if (enabled) "enable" else "disable"
            val output = instrumentation.uiAutomation.executeShellCommand("svc wifi $action")
            ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
            val expectedState = if (enabled) WifiManager.WIFI_STATE_ENABLED else WifiManager.WIFI_STATE_DISABLED
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (wifi.wifiState != expectedState && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(100)
            }
            assertEquals("The handset Wi-Fi radio must change state", expectedState, wifi.wifiState)
        }

        assertTrue("The handset Wi-Fi radio must start enabled", wifi.isWifiEnabled)
        val controller = Ic705WifiBackendController.createDefault(service, radioPrefs(), context)
        try {
            controller.start()
            assertEquals("Initial real radio link", "UP", links.poll(30, TimeUnit.SECONDS))
            try {
                setWifi(false)
                assertEquals("Turning off handset Wi-Fi must take the link down", "DOWN", links.poll(35, TimeUnit.SECONDS))
                assertEquals(WifiManager.WIFI_STATE_DISABLED, wifi.wifiState)
            } finally {
                setWifi(true)
            }
            assertEquals("The controller must reconnect after handset Wi-Fi returns", "UP", links.poll(100, TimeUnit.SECONDS))
        } finally {
            controller.stop()
        }
    }

    /** One AFSK packet on a low-power dummy-load bench with an observer at the radio. */
    @Test
    fun sendsOneBenchPacket() = benchTransmission(interrupt = false)

    @Test
    fun stopsDuringBenchTransmission() = benchTransmission(interrupt = true)

    private fun benchTransmission(interrupt: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("ic705BenchTx") == "true")
        val context = instrumentation.targetContext
        val callsign = PrefsWrapper(context).getCallSsid()
        assertTrue("The operator callsign must be configured", callsign.isNotBlank())
        val text = if (interrupt) "IC705 bench stop " + "X".repeat(35) else "IC705 bench"
        val packet = APRSPacket(callsign, "APRS", arrayListOf(), MessagePacket(callsign, text, "1"))
        val links = LinkedBlockingQueue<String>()
        val service = object : Ic705BackendService {
            override fun postPosterStarted() = Unit
            override fun postLinkOn(link: Int) { links.add("UP") }
            override fun postLinkOff(link: Int) { links.add("DOWN") }
            override fun postAbort(message: String) { links.add("ABORT: $message") }
            override fun postSubmit(text: String) = Unit
            override fun getString(resId: Int) = context.getString(resId)
        }
        val radio = radioPrefs()
        val controller = Ic705WifiBackendController.createDefault(service, radio, context)
        try {
            controller.start()
            assertEquals("Initial real radio link", "UP", links.poll(30, TimeUnit.SECONDS))
            val marker = "bench_packet_${SystemClock.elapsedRealtime()}"
            AppLog.i("IC705.BENCH", marker)
            assertEquals(context.getString(R.string.ic705_backend_tx_ok), controller.update(packet))
            if (interrupt) {
                Thread.sleep(120)
                controller.stop()
            }
            val deadline = SystemClock.elapsedRealtime() + 6_000
            val log = context.noBackupFilesDir.resolve("diagnostic_events/events-current.jsonl")
            var events: List<String>
            do {
                AppLog.flush()
                events = log.useLines { lines ->
                    lines.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                        .map { it.optString("event") }
                        .dropWhile { it != marker }
                        .toList()
                }
                if ("ptt_off_ack" in events) break
                Thread.sleep(100)
            } while (SystemClock.elapsedRealtime() < deadline)
            assertTrue("Radio must ACK PTT ON", "ptt_on_ack" in events)
            if (interrupt) assertTrue("Stop must interrupt an active transmission", "force_release" in events)
            assertTrue("Radio must ACK PTT OFF", "ptt_off_ack" in events)
        } finally {
            controller.stop()
            AppLog.flush()
        }
    }

    private fun radioPrefs(): Ic705BackendPrefs {
        assumeTrue(InstrumentationRegistry.getArguments().getString("ic705Hardware") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = PrefsWrapper(context)
        val radio = object : Ic705BackendPrefs {
            override val address = prefs.getString("ic705.address", "")
            override val username = prefs.getString("ic705.username", "")
            override val password = prefs.getString("ic705.password", "")
            override val controlPort = prefs.getString("ic705.control_port", "50001").toInt()
        }
        assertTrue("The test radio must be configured", radio.address.isNotBlank() && radio.username.isNotBlank())
        return radio
    }
}
