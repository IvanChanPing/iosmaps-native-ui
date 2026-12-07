package com.iosmaps.rea

/** Purpose: retain GO's value-only destination, mode and selected token across recreation.
 * Invocation: Directions GO -> MainActivity native trip gate. Contract: value-only destination and preview metadata; unsupported modes are rejected,
 * empty stop IDs use matching copied latitude/longitude entries; place IDs ignore coordinate entries.
 * never implicitly Drive. Opaque token must not be logged. Verification: source review; runtime pending. */
internal data class NavigationRequest(
    val placeId: String?, val name: String, val lat: Double, val lon: Double,
    val hasCoordinates: Boolean, val stopIds: List<String>, val stopNames: List<String>,
    val mode: TravelMode?, val routeToken: String?,
    val stopLats: List<Double>, val stopLons: List<Double>,
    val avoidTolls: Boolean = false, val avoidHighways: Boolean = false, // Directions Avoid pill (token path already encodes them)
) {
    companion object {
        /** Same validation the old Intent hand-off did: coordinates count only when finite and in range;
         * blank tokens are dropped; stop lists stay empty unless GO had more than one destination stop. */
        fun forGo(placeId: String?, name: String, coordinates: Pair<Double, Double>?, mode: TravelMode, routeToken: String?,
                  stopIds: List<String>, stopNames: List<String>, stopLats: List<Double>, stopLons: List<Double>,
                  avoidTolls: Boolean = false, avoidHighways: Boolean = false): NavigationRequest {
            val lat = coordinates?.first ?: Double.NaN
            val lon = coordinates?.second ?: Double.NaN
            return NavigationRequest(placeId, name, lat, lon,
                coordinates != null && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0,
                stopIds, stopNames, mode, routeToken?.takeIf { it.isNotBlank() }, stopLats, stopLons, avoidTolls, avoidHighways)
        }
    }
}

