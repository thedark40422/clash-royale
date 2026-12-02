package app.skyshield

import android.graphics.RectF
import java.util.Locale
import kotlin.math.*

class Obs(val det: Det, val cls: ObjClass, val az: Double?, val el: Double?)
class Sample(val t: Long, val az: Double, val el: Double)

class Track(val id: Int, var label: String, var cls: ObjClass, val firstMs: Long) {
    val box = RectF()
    var score = 0f; var maxScore = 0f; var lastMs = firstMs; var hits = 0
    var az = Double.NaN; var el = Double.NaN
    var azRate = 0.0; var elRate = 0.0; var speed = 0.0; var erratic = false
    val hist = ArrayDeque<Sample>()
    val alerted = HashSet<Level>()
    var adsb: AdsbAc? = null
    val confirmed: Boolean get() = hits >= 3

    private fun f(v: Double) = String.format(Locale.US, "%.1f", v)

    fun motionText(): String {
        if (az.isNaN()) return "movement unavailable (no orientation sensor data)"
        if (speed < 0.8) return "nearly stationary (${f(speed)}°/s)"
        val h = azRate * cos(Math.toRadians(el))
        val parts = ArrayList<String>()
        if (abs(h) >= 0.5) parts += "moving across the sky toward ${Geo.cardinal(az + if (h > 0) 90 else -90)} at ${f(abs(h))}°/s"
        if (abs(elRate) >= 0.5) parts += (if (elRate > 0) "climbing " else "descending ") + "${f(abs(elRate))}°/s"
        val s = "apparent movement: " + parts.joinToString(", ")
        return if (erratic) "$s; erratic direction changes" else s
    }
}

class Tracker {
    private val tracks = ArrayList<Track>()
    private var nextId = 1

    fun active(): List<Track> = tracks.toList()

    fun update(obs: List<Obs>, now: Long): List<Track> {
        class Cand(val ti: Int, val oi: Int, val d: Float)
        val cands = ArrayList<Cand>()
        for ((ti, t) in tracks.withIndex()) for ((oi, o) in obs.withIndex()) {
            val b = o.det.box
            val d = hypot(t.box.centerX() - b.centerX(), t.box.centerY() - b.centerY())
            val lim = max(0.12f, max(t.box.width(), t.box.height()) * 1.5f)
            if (d < lim) cands += Cand(ti, oi, d)
        }
        cands.sortBy { it.d }
        val used = BooleanArray(obs.size)
        val matched = HashSet<Int>()
        for (c in cands) {
            if (c.ti in matched || used[c.oi]) continue
            matched += c.ti; used[c.oi] = true
            apply(tracks[c.ti], obs[c.oi], now)
        }
        for ((i, o) in obs.withIndex()) if (!used[i]) {
            val t = Track(nextId++, o.det.label, o.cls, now)
            apply(t, o, now); tracks += t
        }
        val expired = tracks.filter { now - it.lastMs > 1500 }
        tracks.removeAll(expired.toSet())
        return expired
    }

    /** Remove and return every track (used when monitoring pauses). */
    fun flush(): List<Track> { val l = tracks.toList(); tracks.clear(); return l }

    private fun apply(t: Track, o: Obs, now: Long) {
        t.score = if (t.hits == 0) o.det.score else 0.6f * t.score + 0.4f * o.det.score
        if (o.det.score >= t.maxScore) { t.maxScore = o.det.score; t.label = o.det.label; t.cls = o.cls }
        t.box.set(o.det.box); t.lastMs = now; t.hits++
        if (o.az != null && o.el != null) {
            t.hist.addLast(Sample(now, o.az, o.el))
            val recent = t.hist.takeLast(4)
            // circular mean for azimuth
            val sx = recent.sumOf { cos(Math.toRadians(it.az)) }; val sy = recent.sumOf { sin(Math.toRadians(it.az)) }
            t.az = Geo.norm(Math.toDegrees(atan2(sy, sx))); t.el = recent.map { it.el }.average()
            motion(t, now)
        }
    }

    private fun slope(x: List<Double>, y: List<Double>): Double {
        val n = x.size; val sx = x.sum(); val sy = y.sum()
        val sxy = x.indices.sumOf { x[it] * y[it] }; val sxx = x.sumOf { it * it }
        val den = n * sxx - sx * sx
        return if (abs(den) < 1e-9) 0.0 else (n * sxy - sx * sy) / den
    }

    private fun motion(t: Track, now: Long) {
        while (t.hist.isNotEmpty() && now - t.hist.first().t > 4000) t.hist.removeFirst()
        val w = t.hist.filter { now - it.t <= 1500 }
        if (w.size < 4 || w.last().t - w.first().t < 500) {
            t.speed = 0.0; t.azRate = 0.0; t.elRate = 0.0; t.erratic = false; return
        }
        val t0 = w.first().t; val az0 = w.first().az
        val xs = w.map { (it.t - t0) / 1000.0 }
        t.azRate = slope(xs, w.map { Geo.diff(it.az, az0) })
        t.elRate = slope(xs, w.map { it.el })
        t.speed = hypot(t.azRate * cos(Math.toRadians(t.el)), t.elRate)

        // erratic = several sharp reversals of the movement vector within the last 4 s
        val kept = ArrayList<Sample>()
        for (s in t.hist) if (kept.isEmpty() || s.t - kept.last().t >= 250) kept += s
        var flips = 0; var pvx = 0.0; var pvy = 0.0; var have = false
        for (i in 1 until kept.size) {
            val dt = (kept[i].t - kept[i - 1].t) / 1000.0
            val vx = Geo.diff(kept[i].az, kept[i - 1].az) * cos(Math.toRadians(kept[i].el)) / dt
            val vy = (kept[i].el - kept[i - 1].el) / dt
            if (hypot(vx, vy) < 6.0) continue
            if (have && vx * pvx + vy * pvy < 0) flips++
            pvx = vx; pvy = vy; have = true
        }
        t.erratic = flips >= 3
    }
}
