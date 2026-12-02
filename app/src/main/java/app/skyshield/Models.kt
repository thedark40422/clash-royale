package app.skyshield

import android.content.Context
import android.graphics.RectF
import org.json.JSONObject
import kotlin.math.*

enum class Level(val color: Int) {
    INFO(0xFF4FC3F7.toInt()), CAUTION(0xFFFFD54F.toInt()),
    WARNING(0xFFFF9800.toInt()), CRITICAL(0xFFFF3D3D.toInt())
}

enum class ObjClass(val title: String) {
    AIRCRAFT("Aircraft"), HELICOPTER("Helicopter"), DRONE("Drone-like object"),
    ROCKET("Rocket-like object (UNVERIFIED)"), KITE("Kite / small flying object"),
    BIRD("Bird"), OTHER("Unidentified flying object")
}

fun classify(label: String): ObjClass {
    val l = label.lowercase()
    return when {
        "helicopter" in l || "chopper" in l -> ObjClass.HELICOPTER
        "drone" in l || "uav" in l || "quadcopter" in l || "multirotor" in l -> ObjClass.DRONE
        "missile" in l || "rocket" in l -> ObjClass.ROCKET
        "airplane" in l || "aircraft" in l || "plane" in l || "jet" in l || "airliner" in l -> ObjClass.AIRCRAFT
        "kite" in l -> ObjClass.KITE
        "bird" in l -> ObjClass.BIRD
        else -> ObjClass.OTHER
    }
}

/** Raw detection. box is normalised 0..1 in the upright camera frame. */
data class Det(val label: String, val score: Float, val box: RectF)

data class AdsbAc(
    val hex: String, val callsign: String, val type: String,
    val lat: Double, val lon: Double, val altM: Double, val speedKt: Double,
    val squawk: String, val military: Boolean,
    val distM: Double, val bearing: Double, val elev: Double
)

data class AlertRec(
    val timeMs: Long, val level: Level, val method: String, val cls: String, val label: String,
    val confidence: Float, val direction: String, val explanation: String, val shot: String? = null
) {
    fun toJson(): JSONObject = JSONObject().put("t", timeMs).put("lv", level.name).put("m", method)
        .put("c", cls).put("l", label).put("cf", confidence.toDouble()).put("d", direction)
        .put("x", explanation).put("s", shot ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject) = AlertRec(
            o.getLong("t"), Level.valueOf(o.getString("lv")), o.getString("m"), o.getString("c"),
            o.getString("l"), o.getDouble("cf").toFloat(), o.getString("d"), o.getString("x"),
            if (o.isNull("s")) null else o.getString("s")
        )
    }
}

data class DetRec(
    val startMs: Long, val endMs: Long, val cls: String, val label: String, val maxScore: Float,
    val az: Double, val el: Double, val motion: String, val adsb: String?
) {
    fun toJson(): JSONObject = JSONObject().put("a", startMs).put("b", endMs).put("c", cls).put("l", label)
        .put("s", maxScore.toDouble()).put("az", if (az.isNaN()) JSONObject.NULL else az)
        .put("el", if (el.isNaN()) JSONObject.NULL else el).put("m", motion).put("x", adsb ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject) = DetRec(
            o.getLong("a"), o.getLong("b"), o.getString("c"), o.getString("l"), o.getDouble("s").toFloat(),
            o.optDouble("az", Double.NaN), o.optDouble("el", Double.NaN), o.getString("m"),
            if (o.isNull("x")) null else o.getString("x")
        )
    }
}

object Geo {
    private const val R = 6371000.0
    fun norm(a: Double) = ((a % 360) + 360) % 360
    /** signed smallest difference a-b in degrees (-180..180) */
    fun diff(a: Double, b: Double): Double = ((a - b + 540) % 360 + 360) % 360 - 180
    fun cardinal(deg: Double): String {
        val n = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
        return n[(((norm(deg) + 22.5) / 45).toInt()) % 8]
    }
    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2)
        val dp = p2 - p1; val dl = Math.toRadians(lon2 - lon1)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return 2 * R * asin(min(1.0, sqrt(a)))
    }
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val p1 = Math.toRadians(lat1); val p2 = Math.toRadians(lat2); val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        return norm(Math.toDegrees(atan2(y, x)))
    }
    /** elevation angle of a target [dh] metres above the observer at ground distance [groundM], with curvature + refraction. */
    fun elevationDeg(groundM: Double, dh: Double): Double {
        val reff = R * 7.0 / 6.0
        return Math.toDegrees(atan2(dh - groundM * groundM / (2 * reff), groundM))
    }
}

class Prefs(ctx: Context) {
    private val p = ctx.getSharedPreferences("skyshield", Context.MODE_PRIVATE)
    var minScore: Float get() = p.getFloat("minScore", 0.40f); set(v) { p.edit().putFloat("minScore", v).apply() }
    var adsb: Boolean get() = p.getBoolean("adsb", true); set(v) { p.edit().putBoolean("adsb", v).apply() }
    var radiusKm: Int get() = p.getInt("radiusKm", 60); set(v) { p.edit().putInt("radiusKm", v).apply() }
    var ignoreBirds: Boolean get() = p.getBoolean("birds", true); set(v) { p.edit().putBoolean("birds", v).apply() }
    var skyOnly: Boolean get() = p.getBoolean("sky", true); set(v) { p.edit().putBoolean("sky", v).apply() }
    var shots: Boolean get() = p.getBoolean("shots", true); set(v) { p.edit().putBoolean("shots", v).apply() }
    var notify: Boolean get() = p.getBoolean("notify", true); set(v) { p.edit().putBoolean("notify", v).apply() }
    var speedThr: Int get() = p.getInt("speed", 20); set(v) { p.edit().putInt("speed", v).apply() }
    /** 0 = automatic */
    var fov: Int get() = p.getInt("fov", 0); set(v) { p.edit().putInt("fov", v).apply() }
}
