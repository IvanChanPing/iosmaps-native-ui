package com.iosmaps.rea

import com.iosmaps.renderer.demo.NativeRoutes

/** Purpose: retain GO's destination and exact native Drive selection through the foreground start gate.
 * Invocation: Directions GO -> MainActivity safety/permission/start. Contract: native options retain the
 * original objects in memory only; index and generation bind them to the currently displayed route set.
 * Bundle restoration intentionally loses these references and must ask the user to choose a preview again.
 * Other modes/stop metadata retain their existing contract. Tokens and route objects are never logged. */
internal data class NavigationRequest(
    val placeId: String?, val name: String, val lat: Double, val lon: Double,
    val hasCoordinates: Boolean, val stopIds: List<String>, val stopNames: List<String>,
    val mode: TravelMode?, val routeToken: String?,
    val stopLats: List<Double>, val stopLons: List<Double>,
    val avoidTolls: Boolean = false, val avoidHighways: Boolean = false, // Same avoids used by the preview and native session.
    val nativeRoutes: List<NativeRoutes.Option>? = null, val nativeRouteIndex: Int = -1,
    val nativeRouteGeneration: Int = -1, val nativeOriginIsUser: Boolean = false,
) {
    companion object {
        /** Same validation the old Intent hand-off did: coordinates count only when finite and in range;
         * blank tokens are dropped; stop lists stay empty unless GO had more than one destination stop. */
        fun forGo(placeId: String?, name: String, coordinates: Pair<Double, Double>?, mode: TravelMode, routeToken: String?,
                  stopIds: List<String>, stopNames: List<String>, stopLats: List<Double>, stopLons: List<Double>,
                  avoidTolls: Boolean = false, avoidHighways: Boolean = false,
                  nativeRoutes: List<NativeRoutes.Option>? = null, nativeRouteIndex: Int = -1,
                  nativeRouteGeneration: Int = -1, nativeOriginIsUser: Boolean = false): NavigationRequest {
            val lat = coordinates?.first ?: Double.NaN
            val lon = coordinates?.second ?: Double.NaN
            return NavigationRequest(placeId, name, lat, lon,
                coordinates != null && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0,
                stopIds, stopNames, mode, routeToken?.takeIf { it.isNotBlank() }, stopLats, stopLons, avoidTolls, avoidHighways,
                nativeRoutes?.toList(), nativeRouteIndex, nativeRouteGeneration, nativeOriginIsUser)
        }
    }
}

