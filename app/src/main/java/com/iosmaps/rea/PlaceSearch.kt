package com.iosmaps.rea

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.shape.CircleShape
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * Purpose: Apple place search for the existing search sheet, map pins and place cards.
 * Invocation: typing, Search, Recents, Find Nearby, Search here and suggestion selection.
 * Contract: dispatcher.arpc type 60; worker-only HTTP, main-thread state/callback publication,
 * generation guards, RecentSearches and existing status strings. Normal queries use a small
 * map-centre viewport; Search here uses and filters to the visible rectangle.
 * Apple IDs are apple:<unsigned decimal muid>; address IDs retain coordinate/name/address.
 * Legacy Google IDs/details/photos and the Routes API key remain compatible.
 * Diagnostics: existing auto-uploaded DiagLog, with HTTP, ARPC and protobuf status/counts.
 * Visual: existing result/suggestion rows, bold matches, red pins and selected card.
 * Verification: geo.proto and saved live replies reviewed; no Android compile or UI execution.
 */
/** Mark My Location (resting-sheet footer, iOS sim 2026-12-05): a spot with no Google place ID. Its id is
 * "marked:<lat>,<lon>"; Directions / ETA / navigation route to its coordinates and the place card skips the Google +
 * Apple lookups for it (all checks go through this helper). */
internal fun isMarkedId(id: String?): Boolean = id?.startsWith("marked:") == true

data class PlaceResult(val id: String, val name: String, val address: String?, val type: String?, val lat: Double, val lon: Double)

/** Purpose/Contract: preserve labels and bold character ranges; an Apple address carries its exact
 * result, a business carries apple:<muid>, and a query carries its completion in full.
 * Invocation: search rows and Add Stop. Verification: saved Apple variants and source callers. */
data class PlaceSuggestion(val placeId: String?, val main: String, val secondary: String?, val full: String, val mainMatches: List<IntRange> = emptyList(),
    val resolvedPlace: PlaceResult? = null)


object PlaceSearch {
    private const val BASE = "https://places.googleapis.com/v1"
    private const val FIELDS = "id,displayName,formattedAddress,location,primaryTypeDisplayName"
    // Place card (IosChrome.PlaceBody); contract read with curl 2026-11-29 (Charminar sample).
    private const val FALLBACK_FIELDS = "displayName,primaryTypeDisplayName,formattedAddress,shortFormattedAddress,editorialSummary,regularOpeningHours.weekdayDescriptions,nationalPhoneNumber,websiteUri,reviews"
    private const val DETAIL_FIELDS = "nationalPhoneNumber,websiteUri,currentOpeningHours.openNow,regularOpeningHours.openNow,rating,userRatingCount,photos.name"
    private val main = Handler(Looper.getMainLooper())
    private var apiKey: String = ""
    // Bumped by every new request so a slow, older reply can't overwrite a newer one.
    @Volatile private var generation = 0
    // Query of the last explicit search: the 300 ms typing debounce must not replace its results.
    private var lastSearchQuery: String? = null

    val suggestions = mutableStateListOf<PlaceSuggestion>()
    val results = mutableStateListOf<PlaceResult>()
    var selectedId by mutableStateOf<String?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set

    /** Map centre for locationBias; set by MainActivity. Null → no bias. */
    var biasProvider: () -> Pair<Double, Double>? = { null }
    /** Visible map area [south, west, north, east] for "Search this area" (user 2026-12-05); set by MainActivity. */
    var areaProvider: () -> DoubleArray? = { null }
    /** MainActivity draws pins / moves the camera / clears pins. */
    // flyCamera=false when the caller selects the place right after (pickSuggestion): select() flies once; two
    // back-to-back animateCamera calls cancel each other (log 2026-12-04: "camera fly result" + "camera fly select" 4 ms apart).
    var onResultsShown: (places: List<PlaceResult>, flyCamera: Boolean) -> Unit = { _, _ -> }
    /** Search results list arrived (keyboard Search / Recents / Find Nearby) — MainScreen lowers the sheet (LiveTune.searchResultsDetent). */
    var onResultsListed: () -> Unit = {}
    /** Place X went back to the results (user 2026-12-05 "search minimize but return"): MainScreen lowers the sheet. */
    var onBackToResults: () -> Unit = {}
    var onPlaceSelected: (PlaceResult) -> Unit = {}
    /** Selected place-card X/Back tells the map to fade only this place's added pin. */
    var onPlaceDeselected: (String) -> Unit = {}
    var onCleared: () -> Unit = {}
    /** Place card Distance cell: user's last-known (lat, lon); MainActivity supplies it. */
    var userProvider: () -> Pair<Double, Double>? = { null }

    /** The selected result, or null (place card shows while non-null). */
    val selectedPlace: PlaceResult? get() = selectedId?.let { id -> results.firstOrNull { it.id == id } }

    /** Purpose: retain one marked coordinate independently of search/card visibility, using this existing owner.
     * Invocation: footer, map long-press, saved mark reopening and Remove. Contract: main-thread state;
     * each replacement/removal invalidates older geocoder/restore replies. JSON preferences retain the current mark
     * across process restarts; Activity rebind redraws it without selecting a card.
     * Visual: one red marked pin survives card minimisation, X and a new search until Remove/replacement.
     * Verification: source/PSI review; Android UI and geocoder execution require an authorized build. */
    var markedPlace by mutableStateOf<PlaceResult?>(null); private set
    private var markGeneration = 0
    private const val MARK_PREFS = "com.iosmaps.rea.marked"
    private const val MARK_KEY = "place"
    private var markRestoreStarted = false
    internal var onMarkedChanged: () -> Unit = {}

    internal fun markedCoordinates(lat: Double, lon: Double): String =
        "%.6f, %.6f".format(java.util.Locale.US, lat, lon)

    /** Purpose/Invocation: MainActivity starts one off-main read beside its other store loads.
     * Contract: strict complete JSON record, finite coordinates and matching marked ID; bad records log and stay absent.
     * Only main publishes, and a newer user operation wins over the disk reply. Retain only application Context.
     * Visual: redraw the red pin only; never select, fly to it or open its card. Verification: source/parser, no device run. */
    fun loadMarked(context: Context) {
        if (markRestoreStarted) return
        markRestoreStarted = true
        val app = context.applicationContext
        appCtx = app
        val request = markGeneration
        Thread({
            val restored = runCatching {
                val raw = app.getSharedPreferences(MARK_PREFS, Context.MODE_PRIVATE).getString(MARK_KEY, null)
                if (raw == null) {
                    DiagLog.post("mark: restore skipped no saved location")
                    null
                } else {
                    val o = JSONObject(raw)
                    val id = o.opt("id") as? String
                    val name = o.opt("name") as? String
                    val address = o.opt("address") as? String
                    val lat = (o.opt("lat") as? Number)?.toDouble()
                    val lon = (o.opt("lon") as? Number)?.toDouble()
                    require(id != null && isMarkedId(id) && !name.isNullOrBlank() && !address.isNullOrBlank()) { "missing or invalid text fields" }
                    require(lat != null && lon != null && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) { "missing or invalid coordinates" }
                    val coordinates = id.removePrefix("marked:").split(',')
                    require(coordinates.size == 2 && coordinates[0].toDoubleOrNull() == lat && coordinates[1].toDoubleOrNull() == lon) { "id does not match coordinates" }
                    PlaceResult(id, name, address, null, lat, lon)
                }
            }.onFailure { DiagLog.post("mark: restore skipped ${it.message ?: it.javaClass.simpleName}") }.getOrNull()
            if (restored != null) main.post {
                if (request != markGeneration || markedPlace != null) {
                    DiagLog.post("mark: restore skipped newer mark operation")
                    return@post
                }
                ++markGeneration; markedPlace = restored
                onMarkedChanged()
                DiagLog.post("mark: restored ${restored.lat},${restored.lon}")
            }
        }, "MarkedLocationRestore").start()
    }

    /** Purpose/Invocation: drop/move, address completion, saved-mark reopening and Remove persist the current mark.
     * Contract: same private JSON/apply pattern as HomeWorkPlaces/FavouritePlaces; one atomic snapshot or key removal.
     * Disk writes are asynchronous; only application Context is retained. Verification: source/parser, restart pending. */
    private fun saveMarked() {
        val app = appCtx ?: run { DiagLog.post("mark: save skipped no context"); return }
        val place = markedPlace
        runCatching {
            val editor = app.getSharedPreferences(MARK_PREFS, Context.MODE_PRIVATE).edit()
            if (place == null) editor.remove(MARK_KEY).apply()
            else editor.putString(MARK_KEY, JSONObject().put("id", place.id).put("name", place.name)
                .put("address", place.address ?: markedCoordinates(place.lat, place.lon)).put("lat", place.lat).put("lon", place.lon).toString()).apply()
            DiagLog.post(if (place == null) "mark: cleared" else "mark: saved")
        }.onFailure { DiagLog.post("mark: save failed ${it.javaClass.simpleName}") }
    }

    /** Purpose/Invocation: drop or move the marked pin immediately, then resolve its street address.
     * Contract: coordinates are authoritative; Geocoder runs off-main and only the latest generation publishes.
     * No provider/empty/error keeps coordinates visible; drop/move and resolved address each persist the record.
     * Address completion never reopens a dismissed card.
     * Visual: Marked Location card and red pin appear before the lookup; existing distance/ETA use the new ID.
     * Verification: source guards and PSI; real provider and long-press interaction not exercised. */
    fun markLocation(context: Context, lat: Double, lon: Double) {
        if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
            DiagLog.post("mark: invalid coordinates"); return
        }
        val moved = markedPlace != null
        val request = ++markGeneration
        val place = PlaceResult("marked:$lat,$lon", "Marked Location", markedCoordinates(lat, lon), null, lat, lon)
        appCtx = context.applicationContext
        markedPlace = place
        saveMarked()
        lastSearchQuery = null; MapChromeState.showSearchHere = false
        onMarkedChanged()
        DiagLog.post("mark: ${if (moved) "moved" else "dropped"} $lat,$lon")
        openPlace(place)
        val app = context.applicationContext
        Thread({
            @Suppress("DEPRECATION")
            val address = try {
                if (android.location.Geocoder.isPresent()) android.location.Geocoder(app, java.util.Locale.getDefault())
                    .getFromLocation(lat, lon, 1)?.firstOrNull()?.getAddressLine(0)?.takeIf { it.isNotBlank() }
                else null
            } catch (e: Exception) {
                DiagLog.post("mark: geocoder failed ${e.javaClass.simpleName}"); null
            }
            main.post {
                if (request != markGeneration || markedPlace?.id != place.id) return@post
                val resolved = place.copy(address = address ?: place.address)
                markedPlace = resolved
                saveMarked()
                val index = results.indexOfFirst { it.id == place.id }
                if (index >= 0) results[index] = resolved
                onMarkedChanged()
                DiagLog.post("mark: ${if (address == null) "coordinates fallback" else "address updated"}")
            }
        }, "MarkedLocation").start()
    }

    /** Purpose/Invocation: explicit Remove deletes only the current marked pin, never saved favourites.
     * Contract: displayed ID must still be current; invalidate lookup and clear preferences before redraw/selection dismissal.
     * Visual: pin disappears and its card closes; unrelated search results survive. Verification: source/PSI. */
    fun removeMarked(id: String) {
        if (markedPlace?.id != id) return
        ++markGeneration; markedPlace = null
        saveMarked()
        if (selectedId == id) deselect()
        results.removeAll { it.id == id }
        onMarkedChanged()
        DiagLog.post("mark: removed")
    }

    /** Purpose/Invocation: place-card X/Back returns to results and dismisses the selected map pin.
     * Contract: capture the old ID before clearing selection; retain result rows for reselection.
     * Visual: MainActivity forwards that ID to the existing pin fade, leaving other result pins intact.
     * Verification: source/caller and syntax checks; device X/Back/reselection testing pending. */
    /** true when the shown place was opened directly (map POI, Places tile, favourite star) rather than picked from a
     * search's results; the place X then goes back home instead of to a results list (user 2026-12-05 "X in place should
     * go back to previous, whether that be the existing search or ..."). */
    var openedDirect by mutableStateOf(false); private set

    /** Open a known place without a search (Places tile, favourite star): same steps openPlaceId runs after its fetch,
     * so the in-sheet card (selectedPlace = a member of results) can show it. */
    fun openPlace(place: PlaceResult) {
        DiagLog.post("places open direct")
        // Purpose/Contract: a saved coordinate record becomes and persists the current mark; the same ID keeps its resolved address.
        // Invocation: favourite tile/star, marked pin and openPlaceId. Verification: source/PSI; persistence UI pending.
        if (isMarkedId(place.id) && markedPlace?.id != place.id) {
            ++markGeneration; markedPlace = place; saveMarked(); onMarkedChanged()
            DiagLog.post("mark: restored ${place.lat},${place.lon}")
        }
        generation++
        suggestions.clear(); results.clear(); status = null
        val opened = markedPlace?.takeIf { isMarkedId(place.id) && it.id == place.id } ?: place
        results.add(opened); onResultsShown(listOf(opened), false); select(opened)
        openedDirect = true
    }

    fun deselect() {
        val id = selectedId ?: return
        DiagLog.post("places deselect")
        selectedId = null
        onPlaceDeselected(id)
    }

    /** Purpose/Invocation: existing card worker requests details. Contract: Apple IDs return exact
     * cached/lookup basics through the existing JSON adapter; legacy IDs retain rich Google details.
     * Apple omits open/rating/photo fields. Verification: current consumers and wire schema. */
    fun fetchDetails(id: String): JSONObject? =
        if (AppleSearch.isId(id)) AppleSearch.resolve(id)?.json() else get("places/$id", DETAIL_FIELDS)

    /** Purpose: resolve an ID without changing search/card state. Invocation: native GO, Add Stop
     * and route workers. Contract: Apple MUID lookup or self-contained address/marked coordinates;
     * legacy Google IDs retain their parser. Verification: schema and all routing callers. */
    internal fun resolveNavigationPlace(id: String): PlaceResult? {
        if (AppleSearch.isId(id)) return AppleSearch.resolve(id)?.place
        if (isMarkedId(id)) {
            val xy = id.removePrefix("marked:").split(',')
            val lat = xy.getOrNull(0)?.toDoubleOrNull()
            val lon = xy.getOrNull(1)?.toDoubleOrNull()
            return if (xy.size == 2 && AppleSearch.validCoordinate(lat, lon))
                PlaceResult(id, "Marked Location", markedCoordinates(lat!!, lon!!), null, lat, lon) else null
        }
        return parsePlace(get("places/$id", FIELDS))
    }

    /** Purpose/Invocation: legacy rich-card fallback worker. Contract: Apple IDs return Apple basics,
     * never Google's endpoint; legacy IDs retain the original independent Google field mask.
     * Verification: PlaceCardData caller/schema; Apple rich components remain a separate follow-up. */
    fun fetchFallback(id: String): JSONObject? =
        if (AppleSearch.isId(id)) AppleSearch.resolve(id)?.json() else get("places/$id", FALLBACK_FIELDS)

    /** Blocking (worker thread): one photo as JPEG bytes (media endpoint redirects once to the image). */
    fun photoBytes(name: String): ByteArray? {
        if (apiKey.isEmpty()) return null
        return try {
            val c = URL("$BASE/$name/media?maxHeightPx=400&key=$apiKey").openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 15_000
            try {
                if (c.responseCode != 200) { DiagLog.post("place photo http ${c.responseCode}"); null } else c.inputStream.use { it.readBytes() }
            } finally { c.disconnect() }
        } catch (e: Exception) { DiagLog.post("place photo failed: ${e.javaClass.simpleName} ${e.message}"); null }
    }

    private var appCtx: Context? = null // for RecentSearches (remember latest search, user 2026-11-29)

    /** Same Google key, used by Directions (Routes API computeRoutes). */
    fun apiKeyForRoutes(): String = apiKey

    fun init(context: Context) {
        appCtx = context.applicationContext
        apiKey = try {
            context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA)
                .metaData?.getString("com.google.android.geo.API_KEY").orEmpty()
        } catch (e: Exception) { "" }
        DiagLog.post("places init keyPresent=${apiKey.isNotEmpty()}")
    }

    /** Purpose/Invocation: debounced typing requests Apple's typed suggestions.
     * Contract: snapshot map bias on main, HTTP off-main, latest generation publishes.
     * Visual: same labels/bold ranges; transport failure uses Search failed. Verification: saved replies/source. */
    fun autocomplete(query: String) {
        val q = query.trim()
        if (q == lastSearchQuery) return
        val gen = ++generation
        if (q.isEmpty()) { suggestions.clear(); status = null; return }
        val region = AppleSearch.region(biasProvider())
        Thread {
            val list = AppleSearch.autocomplete(q, region)
            DiagLog.post("places autocomplete n=" + (list?.size ?: 0) + " ok=" + (list != null) + " source=apple")
            main.post {
                if (gen != generation) return@post
                suggestions.clear(); suggestions.addAll(list.orEmpty())
                status = if (list == null) "Search failed" else null
            }
        }.start()
    }

    /** MapChrome "Search here": re-run the last search biased to where the map is now. */
    fun searchHere() { lastSearchQuery?.let { search(it, here = true) } }

    /** Purpose/Invocation: explicit query and Search here share Apple's SEARCH request.
     * Contract: snapshot/validate map providers on main; filter Search here centres locally.
     * Existing Recents, camera/detent callbacks, generations and status labels remain authoritative.
     * Visual: result rows/red pins, no camera flight for Search here. Verification: schema/source. */
    fun search(query: String, here: Boolean = false) {
        if (!here) appCtx?.let { RecentSearches.add(it, query) }
        val q = query.trim(); val gen = ++generation
        if (q.isEmpty()) return
        lastSearchQuery = q
        MapChromeState.showSearchHere = false
        status = "Searching…"; selectedId = null; openedDirect = false
        val area = if (here) areaProvider()?.copyOf()?.takeIf(AppleSearch::validRegion) else null
        val region = area ?: AppleSearch.region(biasProvider())
        Thread {
            val reply = AppleSearch.search(q, region)
            val list = reply.orEmpty().map { it.place }.filter { area == null || AppleSearch.contains(area, it.lat, it.lon) }
            DiagLog.post("places searchText n=" + list.size + " ok=" + (reply != null) + " here=" + here + " area=" + (area != null) + " source=apple")
            main.post {
                if (gen != generation) return@post
                suggestions.clear(); results.clear(); results.addAll(list)
                status = when { reply == null -> "Search failed"; list.isEmpty() && here -> ChromeStrings.searchHereEmpty; list.isEmpty() -> "No Results"; else -> null }
                onResultsShown(list, !here)
                if (list.isNotEmpty() && !here) onResultsListed()
            }
        }.start()
    }

    fun pickSuggestion(s: PlaceSuggestion) {
        DiagLog.post("places pick suggestion hasId=${s.placeId != null}")
        // Address suggestions carry only Apple's approximate autocomplete centre (live 2026-12-08: "1024 Gates Ave"
        // centre -73.93195 vs exact building -73.92256 from SEARCH), so resolve the exact place before opening.
        if (s.resolvedPlace != null && s.placeId?.startsWith("apple-address:") == true) {
            val gen = ++generation; val region = AppleSearch.region(biasProvider())
            status = "Searching…"
            Thread {
                val exact = AppleSearch.exactAddress(s, region)
                DiagLog.post("apple address pick exact=${exact != null}")
                main.post { if (gen == generation) { status = null; openPlace(exact ?: s.resolvedPlace) } }
            }.start()
            return
        }
        s.resolvedPlace?.let { openPlace(it); return }
        val id = s.placeId ?: return search(s.full)
        openPlaceId(id)
    }

    /**
     * Purpose/Invocation: open an exact saved ID from Recents, collections or a provider-backed POI.
     * Contract: Apple MUID lookup or synthetic-address decoding; marked/legacy Google paths remain.
     * Only the current generation publishes. Visual: existing card/pin.
     * Verification: source/schema; the current native map exposes no label POI ID.
     */
    fun openPlaceId(id: String) {
        DiagLog.post("places open id")
        // Purpose/Invocation: marked favourites/recents reopen by coordinates, never through Google Places IDs.
        // Contract: prefer the complete saved record; validate legacy coordinate IDs before constructing a fallback.
        // Visual: the same Marked Location card/pin. Verification: source/PSI; saved-record UI pending.
        if (isMarkedId(id)) {
            val saved = markedPlace?.takeIf { it.id == id } ?: FavouritePlaces.items.firstOrNull { it.id == id }
            val coordinates = id.removePrefix("marked:").split(',')
            val lat = coordinates.getOrNull(0)?.toDoubleOrNull()
            val lon = coordinates.getOrNull(1)?.toDoubleOrNull()
            val place = saved ?: if (coordinates.size == 2 && lat != null && lon != null && lat.isFinite() && lon.isFinite() &&
                lat in -90.0..90.0 && lon in -180.0..180.0) PlaceResult(id, "Marked Location", markedCoordinates(lat, lon), null, lat, lon) else null
            if (place != null) openPlace(place) else { status = "Marked location isn't available"; DiagLog.post("mark: invalid saved location") }
            return
        }
        val gen = ++generation
        status = "Searching…"
        Thread {
            val place = resolveNavigationPlace(id)
            main.post {
                if (gen != generation) return@post
                suggestions.clear(); results.clear()
                DiagLog.post("places details ok=${place != null}")
                if (place == null) { status = "Search failed"; return@post }
                status = null; results.add(place); onResultsShown(listOf(place), false); select(place); openedDirect = true
            }
        }.start()
    }

    /** Purpose: select a real place and record its exact ID in history, preserving same-name places.
     * Invocation: results, map POI and saved-place reopening. Contract: invalidate outstanding search/details replies,
     * consume any Places row Home/Work/Add choice once, then retain existing selection/prefetch callbacks.
     * Verification: source/caller review; Android persistence and UI acceptance pending. */
    fun select(place: PlaceResult) {
        DiagLog.post("places select")
        generation++ // a reply started before the user's pick cannot replace the selected card
        if (HomeWorkPlaces.capture(place)) return // Set up Home/Work sheet shows its Details step; no card, no camera
        selectedId = place.id
        appCtx?.let { RecentSearches.addPlace(it, place) }
        HomeWorkPlaces.onSelected(appCtx, place) // armed Home/Work/Add choice from the Places row
        LookAroundState.prefetch(place.lat, place.lon) // Look Around pre-download (user 2026-11-30)
        onPlaceSelected(place)
    }

    fun clear() {
        generation++; lastSearchQuery = null; MapChromeState.showSearchHere = false
        suggestions.clear(); results.clear(); selectedId = null; status = null
        onCleared()
    }

    private fun parsePlace(o: JSONObject?): PlaceResult? {
        o ?: return null
        val loc = o.optJSONObject("location") ?: return null
        if (!loc.has("latitude") || !loc.has("longitude")) return null
        return PlaceResult(
            id = o.optString("id"),
            name = o.optJSONObject("displayName")?.optString("text")?.takeIf { it.isNotEmpty() } ?: o.optString("formattedAddress"),
            address = o.optString("formattedAddress").takeIf { it.isNotEmpty() },
            type = o.optJSONObject("primaryTypeDisplayName")?.optString("text")?.takeIf { it.isNotEmpty() },
            lat = loc.getDouble("latitude"), lon = loc.getDouble("longitude"),
        )
    }

    /** Purpose: preserve SuggestedPlacesStore's JSON boundary using Apple text search.
     * Invocation: its worker. Contract: circle -> viewport and local radius filter; Apple relevance
     * order, basics only. fieldMask is legacy adapter input. Verification: caller JSON and schema. */
    @Suppress("UNUSED_PARAMETER")
    internal fun searchNearby(body: JSONObject, fieldMask: String): JSONObject? {
        val circle = body.optJSONObject("locationRestriction")?.optJSONObject("circle") ?: return null
        val center = circle.optJSONObject("center") ?: return null
        val lat = center.optDouble("latitude", Double.NaN)
        val lon = center.optDouble("longitude", Double.NaN)
        val radius = circle.optDouble("radius", 2000.0).takeIf { it.isFinite() && it > 0 } ?: return null
        if (!AppleSearch.validCoordinate(lat, lon)) return null
        val types = body.optJSONArray("includedTypes")
        val query = (0 until (types?.length() ?: 0)).mapNotNull { types?.optString(it)?.takeIf(String::isNotBlank) }
            .joinToString(" ") { it.replace('_', ' ') }.ifBlank { "restaurants cafes bakeries" }
        val records = AppleSearch.search(query, AppleSearch.region(lat to lon, radius), 20) ?: return null
        val filtered = records.filter { record ->
            val meters = FloatArray(1)
            android.location.Location.distanceBetween(lat, lon, record.place.lat, record.place.lon, meters)
            meters[0] <= radius
        }.take(body.optInt("maxResultCount", 6).coerceIn(1, 20))
        DiagLog.post("apple nearby n=" + filtered.size)
        return JSONObject().put("places", JSONArray(filtered.map { it.json() }))
    }

    private fun get(path: String, fieldMask: String): JSONObject? = request("GET", path, null, fieldMask)

    /** Blocking HTTP; called on worker threads only. Returns null on any failure (logged). */
    private fun request(method: String, path: String, body: JSONObject?, fieldMask: String?): JSONObject? {
        if (apiKey.isEmpty()) { DiagLog.post("places $path skipped: no API key"); return null }
        return try {
            val c = URL("$BASE/$path").openConnection() as HttpURLConnection
            c.requestMethod = method; c.connectTimeout = 10_000; c.readTimeout = 10_000
            c.setRequestProperty("X-Goog-Api-Key", apiKey)
            fieldMask?.let { c.setRequestProperty("X-Goog-FieldMask", it) }
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            try {
                val code = c.responseCode
                if (code != 200) {
                    val err = c.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    DiagLog.post("places $path http $code ${err.replace(Regex("\\s+"), " ").take(800)}"); null
                } else JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            } finally { c.disconnect() }
        } catch (e: Exception) {
            DiagLog.post("places $path failed: ${e.javaClass.simpleName} ${e.message}"); null
        }
    }
}

/**
 * searchResultsList — shown in the card body whenever the search field has text:
 * suggestion rows while typing (magnifier + name + grey address), result rows after a search
 * (pin + name + grey "type · address"), the selected result tinted blue-grey, or a grey status line
 * ("Searching…", "No Results", "Search failed"). Row geometry reuses ExtrasProvisional (not REA-traced).
 * Appearance contract: names/icons read MapsAppearance at composition time for the profile Day/Night/Auto choice.
 * Verification: Kotlin syntax/source review; runtime colors and selection pending an authorized build.
 */
/** One search/suggestion row; key travels with the row so count and keys always come from the same snapshot. */
private data class SearchRow(val icon: Int, val text: Pair<String, String?>, val onTap: () -> Unit, val key: String)

@Composable
internal fun SearchResultsList(state: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState()) {
        // Codex lag item 4: derive the row presentation when the result/suggestion lists change, not on every
        // recomposition (selection changes recompose this list). The lists are mutableStateListOf mutated in place,
        // so derivedStateOf (reads contents) is used instead of remember keyed by list identity.
        // Crash fix 2026-12-06 (phone CRASH-PREV: IndexOutOfBounds in the key lambda, PlaceSearch.kt:537): the lazy list
        // read rows.size from this derived state but keys from a separate list captured at composition, so after the
        // lists changed the two disagreed (1 row, 0 keys). Each row now carries its own key from the same snapshot.
        val rows by remember { derivedStateOf<List<SearchRow>> { if (PlaceSearch.results.isNotEmpty()) {
            PlaceSearch.results.map { p ->
                SearchRow(placeGlyph(p.type), p.name to listOfNotNull(p.type, p.address).joinToString(" · ").ifEmpty { null }, { PlaceSearch.select(p) }, "place:${p.id}")
            }
        } else {
            PlaceSearch.suggestions.mapIndexed { i, s -> SearchRow(R.drawable.sf_magnifyingglass, s.main to s.secondary, { PlaceSearch.pickSuggestion(s) }, "suggestion:${s.placeId ?: s.full}:$i") }
        } } }
        val selectedIndex = PlaceSearch.results.indexOfFirst { it.id == PlaceSearch.selectedId }
        // Purpose/Invocation: results/suggestions occupy one bounded viewport rather than an eager scrolling Column.
        // Contract: place IDs retain lazy rows; each item owns its existing separator and only the outside group corners.
        // Visual: same rounded group, badges, highlighted row and spacing. Verification: PSI/source; phone layout cost pending.
        androidx.compose.foundation.lazy.LazyColumn(state = state,
            modifier = Modifier.fillMaxWidth().padding(horizontal = MapsUiSpacing.contentHorizontalPaddingPoints.dp).perfLayout("search results"),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = if (rows.isEmpty()) 0.dp else 16.dp),
        ) {
            PlaceSearch.status?.let { status -> item(key = "status", contentType = "status") {
                BasicText(status, Modifier.padding(start = 4.dp, top = 8.dp, bottom = 12.dp),
                    style = TextStyle(fontFamily = MapsTypography.family, color = Verified_secondaryGray, fontSize = 15.sp))
            } }
            items(rows.size, key = { rows[it].key }, contentType = { "searchRow" }) { i ->
                val (icon, text, onTap) = rows[i]
                val top = if (i == 0) ExtrasProvisional.groupCorner else 0.dp
                val bottom = if (i == rows.lastIndex) ExtrasProvisional.groupCorner else 0.dp
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)).background(ExtrasProvisional.groupColor)) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = ExtrasProvisional.rowHeight + 8.dp)
                        .background(if (i == selectedIndex) Color(0x1F0088FF) else Color.Transparent)
                        .clickable { DiagLog.post("search row tap index=$i"); onTap() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // iOS 26 search rows (user screenshot 2026-12-04): glyph inside a 30dp round badge — grey for queries, blue for places.
                    // Size from the user's iOS close-up (2026-12-04): badge ≈ 0.47 × row pitch -> 25dp at our row height (was 30, "too big").
                    // Place rows: the iOS badge itself (own colour/ring/shadow), scaled so a 19 pt circle = searchBadgeDp.
                    if (LiveTune.iosSearchLook && icon != R.drawable.sf_magnifyingglass) Box(Modifier.size(LiveTune.searchBadgeDp.dp), contentAlignment = Alignment.Center) {
                        val badge = painterResource(icon)
                        val k = LiveTune.searchBadgeDp / IOS_POI_CIRCLE_PT / IOS_POI_PX_PER_PT
                        Image(badge, contentDescription = null, modifier = Modifier.requiredSize((badge.intrinsicSize.width * k).dp, (badge.intrinsicSize.height * k).dp))
                    } else if (LiveTune.iosSearchLook) Box(Modifier.size(LiveTune.searchBadgeDp.dp).clip(CircleShape)
                        .background(if (icon != R.drawable.sf_magnifyingglass) Color(0xFFFF9500) else Color(0xFF8E8E93)), contentAlignment = Alignment.Center) {
                        Image(painterResource(icon), contentDescription = null, modifier = Modifier.height((LiveTune.searchBadgeDp * 0.47f).dp), colorFilter = ColorFilter.tint(Color.White))
                    } else Box(Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                        Image(painterResource(icon), contentDescription = null, modifier = Modifier.height(ExtrasProvisional.rowSymbol), colorFilter = ColorFilter.tint(MapsAppearance.foreground.copy(alpha = 0.56f)))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        // iOS typed suggestions (sim 2026-12-05 "cof"): the typed letters are BOLD, the rest regular.
                        // Suggestion rows only (results list is empty then); LiveTune.boldSuggestionMatches=false = old look.
                        val matches = if (LiveTune.boldSuggestionMatches && PlaceSearch.results.isEmpty()) PlaceSearch.suggestions.getOrNull(i)?.mainMatches.orEmpty() else emptyList()
                        if (matches.isNotEmpty()) BasicText(androidx.compose.ui.text.buildAnnotatedString {
                            append(text.first)
                            matches.forEach { r -> addStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold), r.first, minOf(r.last + 1, text.first.length)) }
                        }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = MapsTypography.family, color = MapsAppearance.foreground, fontSize = ExtrasProvisional.rowTextSize, fontWeight = FontWeight.Normal))
                        else BasicText(text.first, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = TextStyle(fontFamily = MapsTypography.family, color = MapsAppearance.foreground, fontSize = ExtrasProvisional.rowTextSize, fontWeight = FontWeight.Medium))
                        text.second?.let {
                            BasicText(it, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = TextStyle(fontFamily = MapsTypography.family, color = Verified_secondaryGray, fontSize = 13.sp))
                        }
                    }
                }
                if (i < rows.lastIndex) Box(Modifier.fillMaxWidth().padding(start = 52.dp).height(0.5.dp).background(ExtrasProvisional.dividerColor))
                }
            }
        }
}

/** systemGray, mirrored from MainScreen's file-private Verified (H05). */
internal val Verified_secondaryGray = Color(0xFF8E8E93)

/**
 * placeGlyph — iOS POI badge for a place result (map marker + list row). The badges are VectorKit's own artwork, style 11
 * light (gradient fill, white ring, shadow), cut from the decoded Default_Icons-30752 atlas (iosmaps-native-test 195b761,
 * raster_scale 2, so a badge PNG is 2 px per iOS point). iOS picks the badge from mapItem._styleAttributes; we only have the
 * Places API primaryTypeDisplayName, so the text is mapped to the iOS POI type whose badge shows that category (types chosen by
 * looking at the decoded badges: 24 train, 188 metro, 185 tram, 127 bus, 112 fuel, 20 food, 8 cafe, 11 hotel, 19 parking,
 * -1 iOS generic). Order matters: "Gas station"/"Bus station" must not fall into rail.
 */
internal fun placeGlyph(type: String?): Int {
    val t = type?.lowercase() ?: return R.drawable.ios_poi_generic
    return when {
        GlyphFuel.any { it in t } -> R.drawable.ios_poi_fuel
        GlyphMetro.any { it in t } -> R.drawable.ios_poi_metro
        GlyphTram.any { it in t } -> R.drawable.ios_poi_tram
        "bus" in t -> R.drawable.ios_poi_bus
        GlyphRail.any { it in t } -> R.drawable.ios_poi_rail
        "parking" in t -> R.drawable.ios_poi_parking
        GlyphHotel.any { it in t } -> R.drawable.ios_poi_hotel
        GlyphCafe.any { it in t } -> R.drawable.ios_poi_cafe
        GlyphFood.any { it in t } -> R.drawable.ios_poi_restaurant
        else -> R.drawable.ios_poi_generic
    }
}

// Keyword lists built once (Codex lag item 4: placeGlyph rebuilt them per call, per row, per recomposition). Same order/words.
private val GlyphFuel = listOf("gas", "fuel", "petrol")
private val GlyphMetro = listOf("subway", "metro", "underground")
private val GlyphTram = listOf("tram", "light rail")
private val GlyphRail = listOf("train", "rail", "transit")
private val GlyphHotel = listOf("hotel", "motel", "lodging", "inn", "hostel")
private val GlyphCafe = listOf("cafe", "coffee")
private val GlyphFood = listOf("restaurant", "food", "bar", "bakery", "pizza", "diner", "grill")

/** iOS badge PNGs are 2 px per iOS point; a plain iOS POI badge circle is 19 pt across (style visual_points). */
internal const val IOS_POI_PX_PER_PT = 2f
internal const val IOS_POI_CIRCLE_PT = 19f

/**
 * Purpose: minimal keyless Apple dispatcher place client inside this existing file.
 * Invocation: PlaceSearch, Add Stop and Apple place-card workers; never reads Compose/map state.
 * Contract: geo.proto PDPlaceRequest/Response, function 60, default TLS, unknown-field skipping,
 * unsigned MUIDs, bounded response/cache, closed streams, null on logged request/decode failure.
 * No generated messages/dependency or box proxy. Address IDs retain data for ID-only Recents.
 * Verification: saved live search/autocomplete/lookup JSON and schema; Android compile/UI not executed.
 */
internal object AppleSearch {
    private const val ENDPOINT = "https://gsp-ssl.ls.apple.com/dispatcher.arpc"
    private const val USER_AGENT = "geod/1 CFNetwork/3826.400.120 Darwin/25.1.0"
    private const val MAX_REPLY_BYTES = 4 * 1024 * 1024
    private const val CACHE_LIMIT = 128
    private const val BIAS_METERS = 5000.0
    private val cache = LinkedHashMap<String, Record>()

    data class Record(val place: PlaceResult, val phone: String? = null, val website: String? = null) {
        /** Adapter for existing detail/nearby JSON consumers; omitted fields stay absent. */
        fun json(): JSONObject = JSONObject().put("id", place.id)
            .put("displayName", JSONObject().put("text", place.name))
            .put("formattedAddress", place.address)
            .put("primaryTypeDisplayName", place.type?.let { JSONObject().put("text", it) })
            .put("location", JSONObject().put("latitude", place.lat).put("longitude", place.lon))
            .put("nationalPhoneNumber", phone).put("websiteUri", website)
    }

    fun isId(id: String?): Boolean = id?.let { it.startsWith("apple:") || it.startsWith("apple-address:") } == true
    fun validCoordinate(lat: Double?, lon: Double?): Boolean =
        lat != null && lon != null && lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0
    fun validRegion(r: DoubleArray): Boolean = r.size == 4 && r.all { it.isFinite() } &&
        r[0] in -90.0..90.0 && r[2] in -90.0..90.0 && r[0] <= r[2] && r[1] in -180.0..180.0 && r[3] in -180.0..180.0
    fun contains(r: DoubleArray, lat: Double, lon: Double): Boolean =
        lat in r[0]..r[2] && (if (r[1] <= r[3]) lon in r[1]..r[3] else lon >= r[1] || lon <= r[3])

    /** Small viewport retaining the former 5 km bias; longitude wraps at the date line. */
    fun region(at: Pair<Double, Double>?, meters: Double = BIAS_METERS): DoubleArray? {
        at ?: return null
        if (!validCoordinate(at.first, at.second) || !meters.isFinite() || meters <= 0) return null
        val dy = meters / 111320.0
        val dx = (dy / kotlin.math.cos(Math.toRadians(at.first)).coerceAtLeast(0.001)).coerceAtMost(180.0)
        fun wrap(lon: Double) = ((lon + 540.0) % 360.0) - 180.0
        return doubleArrayOf((at.first - dy).coerceAtLeast(-90.0), if (dx == 180.0) -180.0 else wrap(at.second - dx),
            (at.first + dy).coerceAtMost(90.0), if (dx == 180.0) 180.0 else wrap(at.second + dx))
    }

    private fun remember(record: Record): Record = synchronized(cache) {
        cache[record.place.id] = record
        while (cache.size > CACHE_LIMIT) cache.remove(cache.keys.first())
        record
    }

    /** Stable reversible ID: URI escaping prevents separator collisions.
     * opaqueGeoId is never passed to PLACE_LOOKUP: it is not a business MUID. */
    private fun address(lat: Double, lon: Double, name: String, address: String?): Record {
        val id = "apple-address:" + lat + "," + lon + "|" + android.net.Uri.encode(name) + "|" + android.net.Uri.encode(address.orEmpty())
        return remember(Record(PlaceResult(id, name, address, null, lat, lon)))
    }
    private fun restoreAddress(id: String): Record? {
        if (!id.startsWith("apple-address:")) return null
        val parts = id.removePrefix("apple-address:").split('|', limit = 3)
        val xy = parts.firstOrNull()?.split(',').orEmpty()
        val lat = xy.getOrNull(0)?.toDoubleOrNull()
        val lon = xy.getOrNull(1)?.toDoubleOrNull()
        if (parts.size != 3 || xy.size != 2 || !validCoordinate(lat, lon)) return null
        val name = android.net.Uri.decode(parts[1]).takeIf(String::isNotBlank) ?: return null
        return Record(PlaceResult(id, name, android.net.Uri.decode(parts[2]).takeIf(String::isNotBlank), null, lat!!, lon!!))
    }

    /** Blocking lookup. The synchronized bounded cache holds decoded Apple records only. */
    fun resolve(id: String): Record? {
        synchronized(cache) { cache[id] }?.let { return it }
        restoreAddress(id)?.let { return remember(it) }
        if (!id.startsWith("apple:")) return null
        val bits = id.removePrefix("apple:").toULongOrNull()?.takeIf { it != 0uL }?.toLong() ?: return null
        val response = request(5, 5, encode { it.writeUInt64(2, bits) }) ?: return null
        return records(response).firstOrNull { it.place.id == id }
    }

    fun search(query: String, region: DoubleArray?, maxResults: Int = 20): List<Record>? {
        val limit = maxResults.coerceIn(1, 20)
        val parameters = encode {
            it.writeUInt32(2, limit); it.writeString(3, query)
            region?.takeIf(::validRegion)?.let { r -> it.writeByteArray(4, viewport(r)) }
        }
        return request(1, 1, parameters)?.let { records(it).take(limit) }
    }

    /** Exact place for an ADDRESS autocomplete pick: SEARCH "main, secondary" and take the first result (its
     * PLACE_INFO centre is the building). Blocking, worker only. Null when the search fails or is empty. */
    fun exactAddress(s: PlaceSuggestion, region: DoubleArray?): PlaceResult? {
        val text = listOfNotNull(s.main, s.secondary?.takeIf(String::isNotBlank)).joinToString(", ")
        return search(text, region, 1)?.firstOrNull()?.place
    }

    fun autocomplete(query: String, region: DoubleArray?, maxResults: Int = 8): List<PlaceSuggestion>? {
        val limit = maxResults.coerceIn(1, 20)
        val all = encode {
            it.writeString(1, query)
            region?.takeIf(::validRegion)?.let { r -> it.writeByteArray(2, viewport(r)) }
            it.writeInt32(3, limit)
        }
        val parameters = encode { it.writeEnum(1, 1); it.writeByteArray(3, all) }
        val response = request(10, 10, parameters) ?: return null
        val list = response.children(3).flatMap { it.children(10) }.flatMap { it.children(1) }
            .flatMap { it.children(3) }.mapNotNull { entry ->
                val highlight = entry.children(1).firstOrNull()
                val name = highlight?.text(1) ?: return@mapNotNull null
                val extra = entry.children(2).firstOrNull()?.text(1)
                val matches = highlight.children(2).mapNotNull { span ->
                    val start = (span.uint(1) ?: 0L).coerceIn(0L, name.length.toLong()).toInt()
                    val length = (span.uint(2) ?: 0L).coerceIn(0L, name.length.toLong()).toInt()
                    val end = (start + length).coerceAtMost(name.length)
                    if (end > start) start until end else null
                }
                when (entry.uint(3)?.toInt() ?: 0) {
                    0 -> entry.children(4).firstOrNull()?.text(1)?.let {
                        PlaceSuggestion(null, name, extra, it, matches)
                    }
                    1 -> entry.children(5).firstOrNull()?.uint(2)?.takeIf { it != 0L }?.let {
                        PlaceSuggestion("apple:" + java.lang.Long.toUnsignedString(it), name, extra, name, matches)
                    }
                    2 -> {
                        val point = entry.children(6).firstOrNull()?.children(1)?.firstOrNull()
                        val lat = point?.number(1); val lon = point?.number(2)
                        if (!validCoordinate(lat, lon)) null else {
                            val record = address(lat!!, lon!!, name, extra)
                            PlaceSuggestion(record.place.id, name, extra, name, matches, record.place)
                        }
                    }
                    else -> null
                }
            }.distinctBy { it.placeId ?: ("query:" + it.full) }.take(limit)
        DiagLog.post("apple autocomplete n=" + list.size)
        return list
    }

    private fun viewport(r: DoubleArray): ByteArray = encode {
        it.writeByteArray(1, encode { m ->
            m.writeDouble(5, r[0]); m.writeDouble(6, r[1]); m.writeDouble(7, r[2]); m.writeDouble(8, r[3])
        })
    }
    private fun encode(block: (com.google.protobuf.CodedOutputStream) -> Unit): ByteArray {
        val bytes = java.io.ByteArrayOutputStream()
        val coded = com.google.protobuf.CodedOutputStream.newInstance(bytes)
        block(coded); coded.flush()
        return bytes.toByteArray()
    }

    /** Exact probe envelope; log HTTP, envelope and protobuf status separately.
     * Status 20 means no results; incomplete status 2 retains valid records.
     * Errors return null after the actual HTTP/decode attempt finishes. */
    private fun request(type: Int, parameterField: Int, parameters: ByteArray): Node? = try {
        val body = encode { coded ->
            coded.writeString(3, "en-US")
            for (component in 1..5) coded.writeByteArray(5, encode { it.writeEnum(1, component); it.writeUInt32(3, 1) })
            coded.writeEnum(7, type)
            coded.writeByteArray(8, encode { it.writeByteArray(parameterField, parameters) })
            coded.writeString(9, "US")
        }
        val buffer = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(buffer).use {
            it.writeShort(1)
            for (text in listOf("en-US_US", "com.apple.Maps", "26.1.23B85")) {
                val value = text.toByteArray(Charsets.UTF_8); it.writeShort(value.size); it.write(value)
            }
            it.writeInt(60); it.writeInt(body.size); it.write(body)
        }
        val payload = buffer.toByteArray()
        val connection = URL(ENDPOINT).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"; connection.connectTimeout = 10_000; connection.readTimeout = 30_000
            connection.doOutput = true
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            DiagLog.post("apple request type=" + type + " http=" + code)
            if (code != 200) null else java.io.DataInputStream(connection.inputStream).use { input ->
                val version = input.readUnsignedShort(); val arpcType = input.readInt(); val length = input.readInt()
                DiagLog.post("apple arpc version=" + version + " type=" + arpcType + " bytes=" + length)
                require(version == 1 && arpcType == 60 && length in 1..MAX_REPLY_BYTES) { "Invalid ARPC envelope" }
                val bytes = ByteArray(length); input.readFully(bytes)
                require(input.read() == -1) { "Trailing ARPC bytes" }
                val node = decode(bytes, responseShape)
                val status = node.uint(1)?.toInt()
                DiagLog.post("apple response type=" + type + " status=" + status)
                require(status == 0 || status == 2 || status == 20) { "Apple place status " + status }
                require(node.uint(2)?.toInt()?.let { it == type } != false) { "Mismatched place request type" }
                node
            }
        } finally { connection.disconnect() }
    } catch (e: Exception) {
        DiagLog.post("apple request type=" + type + " failed " + e.javaClass.simpleName + " " + e.message?.take(160))
        null
    }

    /** Decode only the used fields; unknown tags/wrong wire types go through skipField. */
    private data class Shape(val uints: Set<Int> = emptySet(), val numbers: Set<Int> = emptySet(),
        val strings: Set<Int> = emptySet(), val messages: Map<Int, Shape> = emptyMap())
    private class Node {
        val uints = mutableMapOf<Int, Long>()
        val numbers = mutableMapOf<Int, Double>()
        val strings = mutableMapOf<Int, MutableList<String>>()
        val messages = mutableMapOf<Int, MutableList<Node>>()
        fun uint(field: Int): Long? = uints[field]
        fun number(field: Int): Double? = numbers[field]
        fun text(field: Int): String? = strings[field]?.firstOrNull { it.isNotBlank() }
        fun children(field: Int): List<Node> = messages[field].orEmpty()
    }
    private val coordinateShape = Shape(numbers = setOf(1, 2))
    private val localizedShape = Shape(strings = setOf(3))
    private val categoryShape = Shape(uints = setOf(1), messages = mapOf(3 to localizedShape))
    private val entityShape = Shape(strings = setOf(2, 6, 27), messages = mapOf(10 to localizedShape, 12 to categoryShape))
    private val placeInfoShape = Shape(messages = mapOf(1 to coordinateShape))
    private val addressShape = Shape(messages = mapOf(1 to Shape(messages = mapOf(3 to Shape(strings = setOf(11))))))
    private val valueShape = Shape(messages = mapOf(1 to entityShape, 2 to placeInfoShape, 5 to addressShape))
    private val componentShape = Shape(uints = setOf(2), messages = mapOf(8 to valueShape))
    private val placeShape = Shape(uints = setOf(1, 2), messages = mapOf(4 to componentShape))
    private val spanShape = Shape(uints = setOf(1, 2))
    private val highlightShape = Shape(strings = setOf(1), messages = mapOf(2 to spanShape))
    private val entryShape = Shape(uints = setOf(3), messages = mapOf(1 to highlightShape, 2 to highlightShape,
        4 to Shape(strings = setOf(1)), 5 to Shape(uints = setOf(2)), 6 to Shape(messages = mapOf(1 to coordinateShape))))
    private val responseShape = Shape(uints = setOf(1, 2), messages = mapOf(4 to placeShape,
        3 to Shape(messages = mapOf(10 to Shape(messages = mapOf(1 to Shape(messages = mapOf(3 to entryShape))))))))

    private fun decode(bytes: ByteArray, shape: Shape, depth: Int = 0): Node {
        require(depth <= 16) { "Place response nesting limit" }
        val input = com.google.protobuf.CodedInputStream.newInstance(bytes)
        val result = Node()
        while (!input.isAtEnd) {
            val tag = input.readTag()
            if (tag == 0) break
            val field = tag ushr 3; val wire = tag and 7
            when {
                wire == 0 && field in shape.uints -> result.uints[field] = input.readUInt64()
                wire == 1 && field in shape.numbers -> result.numbers[field] = input.readDouble()
                wire == 2 && field in shape.strings -> result.strings.getOrPut(field) { mutableListOf() }.add(input.readStringRequireUtf8())
                wire == 2 && field in shape.messages -> result.messages.getOrPut(field) { mutableListOf() }
                    .add(decode(input.readByteArray(), shape.messages.getValue(field), depth + 1))
                else -> require(input.skipField(tag)) { "Unexpected protobuf end group" }
            }
        }
        return result
    }

    private fun records(response: Node): List<Record> = response.children(4).mapNotNull { place ->
        if ((place.uint(2) ?: 0L) !in listOf(0L, 2L)) return@mapNotNull null
        val values = place.children(4).filter { (it.uint(2) ?: 0L) in listOf(0L, 2L) }.flatMap { it.children(8) }
        val entity = values.flatMap { it.children(1) }.firstOrNull()
        val coordinate = values.flatMap { it.children(2) }.flatMap { it.children(1) }.firstOrNull()
        val lat = coordinate?.number(1); val lon = coordinate?.number(2)
        if (!validCoordinate(lat, lon)) return@mapNotNull null
        val formattedAddress = values.flatMap { it.children(5) }.flatMap { it.children(1) }.flatMap { it.children(3) }
            .firstOrNull()?.strings?.get(11)?.filter(String::isNotBlank)?.joinToString(", ")?.takeIf(String::isNotBlank)
        val name = entity?.children(10)?.firstNotNullOfOrNull { it.text(3) } ?: formattedAddress ?: return@mapNotNull null
        val category = entity?.children(12)?.sortedByDescending { it.uint(1) ?: 0L }
            ?.firstNotNullOfOrNull { it.children(3).firstNotNullOfOrNull { text -> text.text(3) } }
            ?: entity?.text(27)?.substringAfterLast('.')?.replace('_', ' ')
        val muid = place.uint(1)?.takeIf { it != 0L }
        val result = if (muid == null) address(lat!!, lon!!, name, formattedAddress).place.copy(type = category)
            else PlaceResult("apple:" + java.lang.Long.toUnsignedString(muid), name, formattedAddress, category, lat!!, lon!!)
        remember(Record(result, entity?.text(2), entity?.text(6)))
    }.distinctBy { it.place.id }
}

