package app.skyshield

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlin.math.*

/** Orientation (rotation vector sensor) + GPS. Phone is assumed to be held in portrait. */
class SensorHub(private val ctx: Context) : SensorEventListener, LocationListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val rotSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    @Volatile private var rm: FloatArray? = null
    @Volatile var sensorAccuracy = SensorManager.SENSOR_STATUS_UNRELIABLE
    @Volatile var headingAccDeg: Double? = null
    @Volatile var location: Location? = null
    @Volatile var locTimeMs = 0L
    @Volatile private var declination = 0f

    val hasCompass: Boolean get() = rotSensor != null
    fun hasLocationPermission() = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun start() {
        rotSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        if (!hasLocationPermission()) return
        try {
            for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
                if (lm.isProviderEnabled(p)) {
                    lm.requestLocationUpdates(p, 2000L, 3f, this, Looper.getMainLooper())
                    lm.getLastKnownLocation(p)?.let { if (location == null) accept(it) }
                }
            }
        } catch (_: SecurityException) { }
    }

    fun stop() {
        sm.unregisterListener(this)
        try { lm.removeUpdates(this) } catch (_: SecurityException) { }
    }

    private fun accept(l: Location) {
        location = l; locTimeMs = System.currentTimeMillis()
        declination = GeomagneticField(l.latitude.toFloat(), l.longitude.toFloat(), l.altitude.toFloat(), System.currentTimeMillis()).declination
    }

    override fun onLocationChanged(l: Location) {
        val stale = System.currentTimeMillis() - locTimeMs > 30_000
        if (l.provider == LocationManager.GPS_PROVIDER || location == null || stale) accept(l)
    }
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    override fun onSensorChanged(e: SensorEvent) {
        val m = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(m, e.values)
        rm = m
        headingAccDeg = if (e.values.size >= 5 && e.values[4] >= 0f) Math.toDegrees(e.values[4].toDouble()) else null
    }
    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) { sensorAccuracy = accuracy }

    fun accuracyText(): String = when (sensorAccuracy) {
        SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> "high"
        SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> "medium"
        SensorManager.SENSOR_STATUS_ACCURACY_LOW -> "low (move phone in a figure-8 to calibrate)"
        else -> "unreliable (move phone in a figure-8 to calibrate)"
    }

    /** (true-north heading, elevation) in degrees of the camera's optical axis. */
    fun cameraDirection(): Pair<Double, Double>? = world(0.0, 0.0, -1.0)

    /**
     * World direction of a camera ray. xn/yn are normalised image coords (0..1, y down);
     * tanH/tanV are tan(half field-of-view) for the current zoom.
     */
    fun ray(xn: Float, yn: Float, tanH: Double, tanV: Double): Pair<Double, Double>? =
        world((xn - 0.5) * 2 * tanH, (0.5 - yn) * 2 * tanV, -1.0)

    // device frame: +X right, +Y up (portrait), +Z out of screen; back camera looks along -Z.
    // rotation matrix rows = East, North, Up.
    private fun world(x: Double, y: Double, z: Double): Pair<Double, Double>? {
        val r = rm ?: return null
        val e = r[0] * x + r[1] * y + r[2] * z
        val n = r[3] * x + r[4] * y + r[5] * z
        val u = r[6] * x + r[7] * y + r[8] * z
        val len = sqrt(e * e + n * n + u * u)
        if (len == 0.0) return null
        return Geo.norm(Math.toDegrees(atan2(e, n)) + declination) to Math.toDegrees(asin((u / len).coerceIn(-1.0, 1.0)))
    }
}
