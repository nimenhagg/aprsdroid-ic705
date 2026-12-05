package org.aprsdroid.app

import android.app.Activity
import android.content.Intent
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import org.aprsdroid.app.data.repository.StorageDatabasePacketPostRepository
import org.aprsdroid.app.map.StationImage
import org.aprsdroid.app.map.imageId
import org.aprsdroid.app.service.PacketPersistenceCoordinator
import org.aprsdroid.app.ui.navigation.MainRoutes
import org.junit.Assert.assertFalse
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView

@RunWith(AndroidJUnit4::class)
class MapPacketInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val center = LatLng(39.9, 116.4)

    @Test
    fun embeddedMapUpdatesWhilePacketsArrive() {
        verifyLiveMarkers(HubActivity::class.java, "aprs-embedded-stations-labels")
    }

    @Test
    fun standaloneMapUpdatesWhilePacketsArrive() {
        verifyLiveMarkers(MapAct::class.java, "aprs-stations-labels")
    }

    private fun verifyLiveMarkers(activityClass: Class<out Activity>, layerId: String) {
        val preferences = PrefsWrapper(context).prefs
        val saved = preferences.all
        val keys = listOf("firstrun", "callsign", "mapmode")
        preferences.edit().putBoolean("firstrun", false)
            .putString("callsign", "N0CALL").putString("mapmode", "amap").commit()

        val call = "T${UUID.randomUUID().toString().take(5).uppercase()}-7"
        val database = StorageDatabase.open(context)
        val parseFailure = AtomicReference<Exception>()
        val packets = PacketPersistenceCoordinator(
            repository = StorageDatabasePacketPostRepository(database),
            callSsid = { "N0CALL" },
            onOwnDigipeat = { _, _ -> },
            onMessage = { _, _, _ -> },
            onPositionPersisted = { _, _, _, _, _ -> },
            onPostUpdated = { _, _, _ -> },
            onLogOnly = { _, _ -> },
            onDebug = {},
            onParseFailure = { _, error -> parseFailure.set(error) },
        )
        val activity = AtomicReference<Activity>()
        val foregroundMap = AtomicReference<Activity>()
        val lifecycle = ActivityLifecycleMonitorRegistry.getInstance()
        val callback = ActivityLifecycleCallback { candidate, stage ->
            if (stage == Stage.RESUMED) {
                if (candidate is MapAct) foregroundMap.set(candidate)
                if (activityClass.isInstance(candidate)) activity.set(candidate)
            }
        }
        try {
            instrumentation.runOnMainSync { lifecycle.addLifecycleCallback(callback) }
            // Launch through the foreground entry point on devices that block background
            // Activity launches from the instrumentation process.
            val launchOutput = ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(
                    "am start -W -n ${context.packageName}/${MapAct::class.java.name}",
                ),
            ).bufferedReader().use { it.readText() }
            await("standalone map resumed ($launchOutput)") { foregroundMap.get() != null }
            if (activityClass == HubActivity::class.java) {
                instrumentation.runOnMainSync {
                    val foreground = checkNotNull(foregroundMap.get())
                    foreground.startActivity(
                        Intent(foreground, activityClass)
                            .putExtra(HubActivity.EXTRA_START_DESTINATION, MainRoutes.MAP),
                    )
                }
            }
            await("${activityClass.simpleName} resumed") { activity.get() != null }
            val launched = checkNotNull(activity.get())
            val mapRef = AtomicReference<MapLibreMap>()
            await("MapLibre view created") {
                var requested = false
                instrumentation.runOnMainSync {
                    findMapView(launched.window.decorView)?.let { mapView ->
                        mapView.getMapAsync { mapRef.set(it) }
                        requested = true
                    }
                }
                requested
            }
            await("station layer ready") {
                val ready = AtomicReference(false)
                instrumentation.runOnMainSync {
                    ready.set(mapRef.get()?.style?.getLayer(layerId) != null)
                }
                ready.get()
            }
            val map = checkNotNull(mapRef.get())
            instrumentation.runOnMainSync { map.moveCamera(CameraUpdateFactory.newLatLngZoom(center, 13.0)) }

            fun receive(payload: String) {
                packets.addPost(StorageDatabase.Companion.Post.TYPE_INCMG, "map test", "$call>APRS:$payload")
                parseFailure.getAndSet(null)?.let { throw AssertionError("Packet parse failed", it) }
            }

            fun renderedImages(): Set<String> {
                val images = AtomicReference(emptySet<String>())
                instrumentation.runOnMainSync {
                    val point = map.projection.toScreenLocation(center)
                    val area = RectF(point.x - 60, point.y - 60, point.x + 60, point.y + 60)
                    images.set(map.queryRenderedFeatures(area, layerId)
                        .filter { it.getStringProperty("call") == call }
                        .map { it.getStringProperty("labeled-icon") }.toSet())
                }
                return images.get()
            }

            assertFalse(renderedImages().isNotEmpty())
            receive("!3954.00N/11624.00E>Initial symbol")
            val firstImage = StationImage(call, "/>").imageId()
            await("initial marker") { renderedImages() == setOf(firstImage) }

            receive("!3954.00N/11624.00E-Replaced symbol")
            val replacement = StationImage(call, "/-").imageId()
            await("replacement marker only") { renderedImages() == setOf(replacement) }

            database.writableDatabase.delete("stations", "CALL = ?", arrayOf(call))
            receive(">Trigger a refresh after the station is removed")
            await("removed marker") { renderedImages().isEmpty() }
        } finally {
            instrumentation.runOnMainSync {
                lifecycle.removeLifecycleCallback(callback)
                activity.get()?.finish()
                if (foregroundMap.get() !== activity.get()) foregroundMap.get()?.finish()
            }
            database.writableDatabase.delete("posts", "CALL = ?", arrayOf(call))
            database.writableDatabase.delete("positions", "CALL = ?", arrayOf(call))
            database.writableDatabase.delete("stations", "CALL = ?", arrayOf(call))
            val editor = preferences.edit()
            for (key in keys) {
                when (val value = saved[key]) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    else -> editor.remove(key)
                }
            }
            editor.commit()
        }
    }

    private fun findMapView(view: View): MapView? {
        if (view is MapView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findMapView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun await(condition: String, check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (check()) return
            SystemClock.sleep(100)
        }
        fail("Timed out waiting for $condition")
    }
}
