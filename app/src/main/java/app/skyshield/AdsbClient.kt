package app.skyshield

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Public community ADS-B feeds (readsb "v2" JSON). External data only - never mixed up with camera detections. */
class AdsbClient {
    @Volatile var aircraft: List<AdsbAc> = emptyList()
    @Volatile var lastOkMs = 0L
    @Volatile var lastError: String? = null
    @Volatile var source = "-"

    private val sources = listOf(
        "airplanes.live" to "https://api.airplanes.live/v2/point/%.4f/%.4f/%d",
        "adsb.fi" to "https://opendata.adsb.fi/api/v2/lat/%.4f/lon/%.4f/dist/%d"
    )

    fun isFresh() = System.currentTimeMillis() - lastOkMs < 20_000

    /** Blocking; call from a worker thread. */
    fun poll(lat: Double, lon: Double, userAltM: Double, radiusKm: Int) {
        val nm = (radiusKm / 1.852).toInt().coerceIn(5, 250)
        val errs = ArrayList<String>()
        for ((name, fmt) in sources) {
            try {
                val body = http(String.format(Locale.US, fmt, lat, lon, nm))
                aircraft = parse(body, lat, lon, userAltM)
                lastOkMs = System.currentTimeMillis(); lastError = null; source = name
                return
            } catch (e: Exception) {
                errs += "$name: ${e.message}"
            }
        }
        lastError = errs.joinToString("; ")
    }

    private fun http(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 6000; c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "SkyShield/1.0 (Android personal use)")
            if (c.responseCode != 200) throw java.io.IOException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }

    private fun parse(body: String, lat: Double, lon: Double, userAlt: Double): List<AdsbAc> {
        val root = JSONObject(body)
        val arr = root.optJSONArray("ac") ?: root.optJSONArray("aircraft") ?: return emptyList()
        val out = ArrayList<AdsbAc>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val la = o.optDouble("lat", Double.NaN); val lo = o.optDouble("lon", Double.NaN)
            if (la.isNaN() || lo.isNaN()) continue
            if (o.optDouble("seen_pos", 0.0) > 20) continue
            var altFt = o.optDouble("alt_geom", Double.NaN)
            if (altFt.isNaN()) { val b = o.opt("alt_baro"); if (b is Number) altFt = b.toDouble() }
            if (altFt.isNaN()) continue                       // on the ground or unknown altitude
            val altM = altFt * 0.3048
            val d = Geo.distanceM(lat, lon, la, lo)
            out += AdsbAc(
                o.optString("hex"), o.optString("flight").trim(), o.optString("t"),
                la, lo, altM, o.optDouble("gs", 0.0), o.optString("squawk"),
                (o.optInt("dbFlags", 0) and 1) != 0,
                d, Geo.bearingDeg(lat, lon, la, lo), Geo.elevationDeg(d, altM - userAlt)
            )
        }
        return out
    }
}
