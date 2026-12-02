package app.skyshield

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Turns tracks + external ADS-B data into alerts. Never labels anything a missile from vision alone. */
class AlertEngine(private val prefs: Prefs, private val store: Store, private val sink: (AlertRec) -> Unit) {
    private val recent = HashMap<String, Pair<Long, Double>>()
    private val adsbSeen = HashMap<String, Long>()
    @Volatile var modelName = "on-device model"
    @Volatile var compassNote = "unknown"

    private fun f(v: Double, d: Int = 0) = String.format(Locale.US, "%.${d}f", v)

    private fun match(t: Track, list: List<AdsbAc>): AdsbAc? {
        if (t.az.isNaN()) return null
        var best: AdsbAc? = null; var bs = Double.MAX_VALUE
        for (a in list) {
            val da = abs(Geo.diff(t.az, a.bearing)); val de = abs(t.el - a.elev)
            if (da <= 8.0 && de <= 12.0 && da + de * 0.5 < bs) { bs = da + de * 0.5; best = a }
        }
        return best
    }

    private fun dirText(t: Track) =
        if (t.az.isNaN()) "Direction unavailable (no compass data)"
        else "Bearing ${f(t.az)}° ${Geo.cardinal(t.az)}, elevation ${f(t.el)}°; ${t.motionText()}"

    @Synchronized
    fun evaluate(tracks: List<Track>, adsb: List<AdsbAc>, adsbFresh: Boolean, frame: Bitmap, now: Long) {
        for (t in tracks) {
            if (!t.confirmed) continue
            if (t.cls == ObjClass.BIRD && prefs.ignoreBirds) continue
            val planeLike = t.cls == ObjClass.AIRCRAFT || t.cls == ObjClass.HELICOPTER
            t.adsb = if (planeLike) match(t, adsb) else null
            val m = t.adsb
            val unusual = t.erratic || (t.speed > prefs.speedThr && m == null)

            val (level, why) = when {
                unusual -> Level.WARNING to ("Unusual visible movement: " +
                    (if (t.erratic) "repeated sharp direction changes." else "fast apparent speed (${f(t.speed, 1)}°/s) and no matching aircraft in the ADS-B feed."))
                planeLike && m != null -> Level.INFO to ("Lines up with ADS-B aircraft ${m.callsign.ifEmpty { m.hex }} (${m.type.ifEmpty { "type n/a" }}), " +
                    "${f(m.distM / 1000, 1)} km away at ${f(m.altM)} m. Normal air traffic is the most likely explanation.")
                planeLike && !adsbFresh -> Level.INFO to "Aircraft-like object. ADS-B data is unavailable (disabled, offline or no GPS), so it could not be checked against known traffic."
                else -> Level.CAUTION to "Object seen by the camera that does not match any aircraft in the ADS-B feed."
            }
            if (level in t.alerted) continue
            t.alerted.add(level)

            val key = "${t.cls}:$level"
            val prev = recent[key]
            if (prev != null && now - prev.first < 20_000 && (t.az.isNaN() || abs(Geo.diff(prev.second, t.az)) < 25)) continue
            recent[key] = now to t.az

            val extra = if (t.cls == ObjClass.ROCKET)
                " A rocket/missile-like shape is only a visual guess by a generic model and is NOT confirmed - treat it as an unidentified object." else ""
            val unc = "Uncertainty: visual classification only ($modelName); distant planes, birds, kites, balloons, stars/planets and " +
                "reflections can be mistaken for each other. Bearing accuracy depends on the phone compass (${compassNote}) and camera field-of-view estimate.$extra"
            val rec = AlertRec(
                now, level, "Camera (visual AI)" + if (m != null) " + ADS-B cross-check" else "",
                t.cls.title, t.label, t.score, dirText(t), "$why\n\n$unc", saveShot(frame, t, level, now)
            )
            store.addAlert(rec); sink(rec)
        }
    }

    /** Alerts that come purely from the external ADS-B feed. */
    @Synchronized
    fun evaluateAdsb(list: List<AdsbAc>, now: Long) {
        for (a in list) {
            val emergency = a.squawk in setOf("7500", "7600", "7700") && a.distM < 15_000
            val military = a.military && a.distM < 25_000
            if (!emergency && !military) continue
            val key = a.hex + if (emergency) "E" else "M"
            val ttl = if (emergency) 10 * 60_000L else 30 * 60_000L
            if (now - (adsbSeen[key] ?: 0L) < ttl) continue
            adsbSeen[key] = now
            val name = a.callsign.ifEmpty { a.hex }
            val rec = if (emergency) AlertRec(
                now, Level.CRITICAL, "ADS-B feed (external data, not camera)", "Aircraft reporting emergency squawk ${a.squawk}", name, -1f,
                "Bearing ${f(a.bearing)}° ${Geo.cardinal(a.bearing)}, ${f(a.distM / 1000, 1)} km away, altitude ${f(a.altM)} m",
                "The aircraft's transponder is broadcasting an emergency code (7500 = unlawful interference, 7600 = radio failure, 7700 = general emergency), " +
                    "reported by a public ADS-B feed. This is not a camera detection and does not by itself mean danger to you. " +
                    "Uncertainty: feed data can be delayed, wrong, or mis-set by the crew."
            ) else AlertRec(
                now, Level.INFO, "ADS-B feed (external data, not camera)", "Military-flagged aircraft", name, -1f,
                "Bearing ${f(a.bearing)}° ${Geo.cardinal(a.bearing)}, ${f(a.distM / 1000, 1)} km away, altitude ${f(a.altM)} m",
                "The feed's database flags this aircraft as military. Routine military flights are common. " +
                    "Uncertainty: the flag comes from a community database and military aircraft often do not broadcast ADS-B at all."
            )
            store.addAlert(rec); sink(rec)
        }
    }

    /** Called when a track disappears: records it in the detection history. */
    fun finish(t: Track) {
        if (!t.confirmed || (t.cls == ObjClass.BIRD && prefs.ignoreBirds)) return
        store.addDetection(
            DetRec(t.firstMs, t.lastMs, t.cls.title, t.label, t.maxScore, t.az, t.el, t.motionText(),
                t.adsb?.let { it.callsign.ifEmpty { it.hex } })
        )
    }

    private fun saveShot(frame: Bitmap, t: Track, level: Level, now: Long): String? {
        if (!prefs.shots) return null
        return try {
            val bmp = frame.copy(Bitmap.Config.ARGB_8888, true)
            val c = Canvas(bmp)
            val p = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 4f; color = level.color }
            val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
            c.drawRect(t.box.left * w, t.box.top * h, t.box.right * w, t.box.bottom * h, p)
            val name = "alert_$now.jpg"
            File(store.shots, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            name
        } catch (e: Exception) { null }
    }
}
