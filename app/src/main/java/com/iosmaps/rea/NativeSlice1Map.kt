package com.iosmaps.rea

import android.graphics.Bitmap
import android.graphics.PointF
import android.os.Bundle
import android.view.View
import com.google.android.gms.maps.GoogleMap
import com.iosmaps.renderer.demo.NativeMapHost
import com.iosmaps.renderer.demo.NativeMarkerLayer

/** Temporary slice boundary. Camera, browse markers and Directions previews are native; later Google rendering is never constructed.
 * UI thread only. No opaque Google CameraUpdate is inspected or sent to the renderer. */
internal class NativeSlice1Map(val host: NativeMapHost) {
    // TODO(slice 2/4): POI/location and modes/snapshots stay guarded; browse pins, routes and live navigation are native.
    val deferredGoogleMap: GoogleMap? = null
    val cameraPosition: CameraPosition get() = host.camera.let { CameraPosition(LatLng(it.lat, it.lng), it.zoom, it.tilt, it.bearing) }
    val minZoomLevel: Float get() = host.minZoomLevel()
    val projection = Projection()
    var onUserTouch: () -> Unit = {}
    init { host.setUserTouchListener { begin(); onUserTouch() } }
    private var generation = 0L
    private var closed = false
    private var pendingLayout: View.OnLayoutChangeListener? = null
    private class Request(val callback: GoogleMap.CancelableCallback?) { var delivered = false }
    private var currentRequest: Request? = null

    private fun complete(request: Request, canceled: Boolean) {
        if (request.delivered) return
        request.delivered = true
        if (currentRequest === request) currentRequest = null
        if (canceled) request.callback?.onCancel() else request.callback?.onFinish()
    }

    private fun begin(): Long {
        val ownGeneration = ++generation
        pendingLayout?.let { host.removeOnLayoutChangeListener(it) }; pendingLayout = null
        val old = currentRequest; currentRequest = null
        host.cancelAnimation(true)
        if (old != null) complete(old, true)
        return ownGeneration
    }
    private fun afterLayout(g: Long, action: () -> Unit) {
        if (closed || g != generation) return
        if (host.width > 0 && host.height > 0) { action(); return }
        val listener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                if (r <= l || b <= t) return
                host.removeOnLayoutChangeListener(this); pendingLayout = null
                if (!closed && g == generation) action()
            }
        }
        pendingLayout = listener; host.addOnLayoutChangeListener(listener)
    }
    private fun CameraPosition.native() = NativeMapHost.Camera(target.latitude, target.longitude, zoom, tilt, bearing)
    private fun apply(update: Slice1CameraUpdate, ms: Int, callback: GoogleMap.CancelableCallback?) {
        if (closed) { callback?.onCancel(); return }
        val g = begin()
        val request = Request(callback)
        // A cancellation callback may synchronously install a newer camera request.
        if (closed || g != generation) { complete(request, true); return }
        currentRequest = request
        val cb = object : NativeMapHost.AnimationCallback {
            override fun onFinish() { complete(request, false) }
            override fun onCancel() { complete(request, true) }
        }
        afterLayout(g) {
            when (update) {
                is Slice1CameraUpdate.Bounds -> update.bounds.let { b -> host.fitBounds(b.southwest.latitude,
                    b.southwest.longitude, b.northeast.latitude, b.northeast.longitude, update.marginPx, ms, cb) }
                else -> {
                    val camera = when (update) {
                        is Slice1CameraUpdate.Pose -> update.camera
                        is Slice1CameraUpdate.TargetZoom -> cameraPosition.copy(target = update.target, zoom = update.zoom)
                        is Slice1CameraUpdate.Bounds -> error("Bounds handled above")
                    }.native()
                    if (ms == 0) { host.moveCamera(camera); cb.onFinish() }
                    else host.animateCamera(camera, ms, cb)
                }
            }
        }
    }
    fun moveCamera(update: Slice1CameraUpdate) = apply(update, 0, null)
    fun animateCamera(update: Slice1CameraUpdate) = apply(update, -1, null)
    fun animateCamera(update: Slice1CameraUpdate, callback: GoogleMap.CancelableCallback) = apply(update, -1, callback)
    fun animateCamera(update: Slice1CameraUpdate, durationMs: Int, callback: GoogleMap.CancelableCallback?) = apply(update, durationMs, callback)
    fun setPadding(l: Int, t: Int, r: Int, b: Int) = host.setMapPadding(l, t, r, b)
    fun setOnMapLongClickListener(listener: (LatLng) -> Unit) = host.setLongPressListener { lat, lng -> listener(LatLng(lat, lng)) }

    /** Slice 2b: UI-thread browse markers. Icons are physical-pixel snapshots; retain them unchanged until removal.
     * ResultPinMotion owns animation/publication, while the host owns drawing and hit testing. */
    fun addMarker(position: LatLng, icon: Bitmap): NativeMarkerLayer.Marker = host.addMarker(position.latitude, position.longitude, icon)
    fun setOnMarkerClickListener(listener: (NativeMarkerLayer.Marker) -> Boolean) = host.setMarkerClickListener { marker -> listener(marker) }

    /** Slice 3b: Directions preview lines share the host's UI-thread overlay and use {lat, lng} pairs.
     * RouteLineMotion owns reveal prefixes; native polylines supply round caps/joins and draw below markers. */
    fun addPolyline(points: List<LatLng>): NativeMarkerLayer.Polyline = host.addPolyline(points.map { doubleArrayOf(it.latitude, it.longitude) })
    fun setOnPolylineClickListener(listener: (NativeMarkerLayer.Polyline) -> Unit) = host.setPolylineClickListener { line -> listener(line) }

    data class VisibleRegion(val latLngBounds: LatLngBounds?)
    inner class Projection {
        fun toScreenLocation(p: LatLng): PointF? = host.toScreen(p.latitude, p.longitude)?.let { PointF(it[0], it[1]) }
        fun fromScreenLocation(p: PointF): LatLng? = host.fromScreen(p.x, p.y)?.let { LatLng(it[0], it[1]) }
        val visibleRegion: VisibleRegion get() {
            // NativeMapHost.visibleBounds uses linear longitude min/max. Build a circular envelope for dateline views.
            if (host.width <= 0 || host.height <= 0) return VisibleRegion(null)
            val corners = listOf(PointF(0f, 0f), PointF(host.width.toFloat(), 0f),
                PointF(0f, host.height.toFloat()), PointF(host.width.toFloat(), host.height.toFloat()))
                .mapNotNull { fromScreenLocation(it) }
            return VisibleRegion(if (corners.isEmpty()) null else LatLngBounds.Builder().apply { corners.forEach { include(it) } }.build())
        }
    }
    fun saveCamera(out: Bundle) {
        host.saveCamera(out)
        val c = cameraPosition
        out.putDoubleArray("slice1.camera", doubleArrayOf(c.target.latitude, c.target.longitude, c.zoom.toDouble(), c.tilt.toDouble(), c.bearing.toDouble()))
    }
    fun restoreCamera(state: Bundle?) {
        if (state == null) return
        host.restoreCamera(state)
        state.getDoubleArray("slice1.camera")?.takeIf { it.size == 5 && it.all { v -> v.isFinite() } }?.let {
            moveCamera(Slice1CameraUpdates.newCameraPosition(CameraPosition(LatLng(it[0], it[1]), it[2].toFloat(), it[3].toFloat(), it[4].toFloat())))
        }
    }
    /** Native GO/resume invalidates both layout-deferred and active browse camera requests. */
    fun cancelCamera() { begin() }
    fun pause() { begin(); host.onPause() }
    fun close() {
        closed = true; begin()
        host.setCameraListener(null); host.setLongPressListener(null); host.setTapListener(null)
        host.setMarkerClickListener(null); host.setPolylineClickListener(null)
        host.setUserTouchListener(null); host.setNavigationEndListener(null); onUserTouch = {}
        host.release()
    }
}

