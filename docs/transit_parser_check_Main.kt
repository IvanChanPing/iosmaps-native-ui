import com.example.applemaps.map.ApplePlaceClient
fun main() {
    val html = java.io.File("/tmp/transitprobe/station_web.html").readText()
    val p = ApplePlaceClient.parsePlace("Astor Place Station", 40.729, -73.991, html) ?: error("no place")
    val t = p.transit ?: error("no transit")
    println("place=${p.name} tz=${t.timezone} window=${t.windowSec} provider=${t.provider} incidents=${t.incidents.size}")
    t.groups.forEach { g -> println("GROUP ${g.title} shield=${g.shield}"); g.directions.forEach { d ->
        println("   ${d.name} | dir=${d.direction} freq=${d.frequency} deps=${d.departures.size} first=${d.departures.firstOrNull()?.let { java.time.Instant.ofEpochMilli(it.timeMs) }} status=${d.departures.firstOrNull()?.status}/${d.departures.firstOrNull()?.statusText}") } }
    t.incidents.forEach { println("INC ${it.title} | ${it.message} | upd=${it.updatedMs?.let { java.time.Instant.ofEpochMilli(it) }} lines=${it.lineMuids}") }
}
