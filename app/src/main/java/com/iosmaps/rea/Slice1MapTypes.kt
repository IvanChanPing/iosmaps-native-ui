package com.iosmaps.rea

/** Slice 1 values: degrees, zoom levels, physical screen pixels. No map SDK objects retained. */
data class LatLng(val latitude: Double, val longitude: Double)
internal data class CameraPosition(val target: LatLng, val zoom: Float, val tilt: Float, val bearing: Float) {
    class Builder(camera: CameraPosition) {
        private var value = camera
        fun bearing(v: Float) = apply { value = value.copy(bearing = v) }
        fun tilt(v: Float) = apply { value = value.copy(tilt = v) }
        fun zoom(v: Float) = apply { value = value.copy(zoom = v) }
        fun build() = value
    }
}
internal data class LatLngBounds(val southwest: LatLng, val northeast: LatLng) {
    fun contains(p: LatLng): Boolean {
        val lng = wrapLongitude(p.longitude)
        return p.latitude in southwest.latitude..northeast.latitude &&
            (if (southwest.longitude <= northeast.longitude) lng in southwest.longitude..northeast.longitude
            else lng >= southwest.longitude || lng <= northeast.longitude)
    }
    class Builder {
        private val points = mutableListOf<LatLng>()
        fun include(p: LatLng) = apply { points += p }
        fun build(): LatLngBounds {
            require(points.isNotEmpty()) { "Cannot fit empty coordinates" }
            val longitudes = points.map { wrapLongitude(it.longitude) }.sorted()
            var gap = -1.0; var index = 0
            for (i in longitudes.indices) {
                val next = if (i == longitudes.lastIndex) longitudes[0] + 360.0 else longitudes[i + 1]
                if (next - longitudes[i] > gap) { gap = next - longitudes[i]; index = i }
            }
            val west = longitudes[(index + 1) % longitudes.size]
            val east = longitudes[index]
            return LatLngBounds(LatLng(points.minOf { it.latitude }, west), LatLng(points.maxOf { it.latitude }, east))
        }
    }
    companion object { fun builder() = Builder() }
}
private fun wrapLongitude(v: Double) = ((v + 180.0) % 360.0 + 360.0) % 360.0 - 180.0

// TODO(slice 3): remove this explicit conversion together with the guarded Google route visuals.
internal fun LatLng.toGoogle() = com.google.android.gms.maps.model.LatLng(latitude, longitude)

internal sealed interface Slice1CameraUpdate {
    data class Pose(val camera: CameraPosition) : Slice1CameraUpdate
    data class TargetZoom(val target: LatLng, val zoom: Float) : Slice1CameraUpdate
    data class Bounds(val bounds: LatLngBounds, val marginPx: Int) : Slice1CameraUpdate
}
internal object Slice1CameraUpdates {
    fun newLatLngZoom(target: LatLng, zoom: Float): Slice1CameraUpdate = Slice1CameraUpdate.TargetZoom(target, zoom)
    fun newCameraPosition(camera: CameraPosition): Slice1CameraUpdate = Slice1CameraUpdate.Pose(camera)
    fun newLatLngBounds(bounds: LatLngBounds, marginPx: Int): Slice1CameraUpdate = Slice1CameraUpdate.Bounds(bounds, marginPx)
}
