package org.aprsdroid.app.map

import android.content.Context
import com.google.gson.JsonObject
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.aprsdroid.app.MapModes
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

internal const val PROPERTY_CALL = "call"
internal const val PROPERTY_ICON = "icon"
internal const val PROPERTY_LABELED_ICON = "labeled-icon"

internal class MapLibreStationCache {
    val images = linkedSetOf<StationImage>()
    var features: List<StationFeature>? = null
    var previousImages: Set<StationImage> = emptySet()
}

internal fun StationImage.imageId(): String =
    if (call == null) "aprs-symbol-${StationMapIconRenderer.encodeImageId(symbol)}"
    else "aprs-station-${StationMapIconRenderer.encodeImageId(call)}-${StationMapIconRenderer.encodeImageId(symbol)}"

internal suspend fun updateMapLibreStations(
    context: Context,
    style: Style,
    snapshot: List<StationFeature>,
    sourceId: String,
    cache: MapLibreStationCache
) {
    // Comment-only changes do not affect MapLibre's symbol layer.
    if (snapshot == cache.features) return
    val wantedImages = stationImages(snapshot)
    val missingImages = wantedImages - cache.images
    val iconSize = (24f * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(24)
    // Canvas/text rasterization and GeoJSON serialization never occupy the UI thread.
    val (images, geoJson) = withContext(Dispatchers.Default) {
        val images = missingImages.associateWith { key ->
            ensureActive()
            if (key.call == null) {
                MapModes.symbol2bitmap(key.symbol, iconSize).apply {
                    density = context.resources.displayMetrics.densityDpi
                }
            } else {
                StationMapIconRenderer.createLabeledStationBitmap(context, key.call, key.symbol, iconSize)
            }
        }
        val features = snapshot.map { station ->
            ensureActive()
            val properties = JsonObject().apply {
                addProperty(PROPERTY_CALL, station.call)
                addProperty(PROPERTY_ICON, StationImage(null, station.symbol).imageId())
                addProperty(PROPERTY_LABELED_ICON, StationImage(station.call, station.symbol).imageId())
            }
            Feature.fromGeometry(Point.fromLngLat(station.lon, station.lat), properties)
        }
        images to FeatureCollection.fromFeatures(features).toJson()
    }
    images.entries.forEachIndexed { index, (key, bitmap) ->
        coroutineContext.ensureActive()
        style.addImage(key.imageId(), bitmap)
        cache.images.add(key)
        // Initial loads can contain many images; leave input/render callbacks time to run.
        if (index % 8 == 7) yield()
    }
    val source = style.getSourceAs<GeoJsonSource>(sourceId) ?: return
    source.setGeoJson(geoJson)
    val retiredImages = retiredStationImages(cache.images, wantedImages, cache.previousImages)
    retiredImages.forEach { style.removeImage(it.imageId()) }
    cache.images.removeAll(retiredImages)
    cache.previousImages = wantedImages
    cache.features = snapshot
}

/** Retain the previous generation while MapLibre applies a non-empty source update asynchronously. */
internal fun retiredStationImages(
    installed: Set<StationImage>,
    wanted: Set<StationImage>,
    previous: Set<StationImage>,
): Set<StationImage> = if (wanted.isEmpty()) installed else installed - wanted - previous
