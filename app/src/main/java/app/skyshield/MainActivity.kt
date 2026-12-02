package app.skyshield

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.CameraSelector
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.skyshield.databinding.ActivityMainBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.atan
import kotlin.math.min
import kotlin.math.tan

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var store: Store
    private lateinit var hub: SensorHub
    private lateinit var engine: AlertEngine
    private val adsb = AdsbClient()
    private val tracker = Tracker()
    @Volatile private var detector: Detector? = null
    @Volatile private var detectorError: String? = null

    private val analysisExec = Executors.newSingleThreadExecutor()
    private val netExec = Executors.newSingleThreadScheduledExecutor()
    private var netTask: ScheduledFuture<*>? = null
    private val ui = Handler(Looper.getMainLooper())

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    @Volatile private var monitoring = true
    @Volatile private var zoom = 1f
    @Volatile private var baseHfovDeg = 65.0
    @Volatile private var cameraState = "Not started"
    @Volatile private var lastError: String? = null
    @Volatile private var fps = 0f
    @Volatile private var inferMs = 0L
    private var lastRun = 0L
    private var frames = 0
    private var fpsT = 0L
    private var permAsked = false
    private var logMode = 0
    private val timeFmt = SimpleDateFormat("MMM d  HH:mm:ss", Locale.US)

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permAsked = true
        resumeAll()
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val s = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(s.left, s.top, s.right, s.bottom); insets
        }

        prefs = Prefs(this); store = Store(this); hub = SensorHub(this)
        engine = AlertEngine(prefs, store) { rec -> runOnUiThread { onAlert(rec) } }
        createChannels()
        setupNav(); setupSettings(); setupLogs(); setupLive()

        analysisExec.execute {
            try {
                val d = Detector(applicationContext)
                detector = d; engine.modelName = d.modelName
            } catch (t: Throwable) {
                detectorError = (t.message ?: t.javaClass.simpleName)
            }
        }
    }

    override fun onResume() { super.onResume(); resumeAll() }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
        netTask?.cancel(false); netTask = null
        hub.stop()
        provider?.unbindAll(); camera = null; cameraState = "Stopped (app in background)"
        tracker.flush().forEach { engine.finish(it) }
        b.root.keepScreenOn = false
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExec.shutdown(); netExec.shutdownNow()
        detector?.close()
    }

    private fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun missingPerms(): List<String> {
        val l = ArrayList<String>()
        if (!granted(Manifest.permission.CAMERA)) l += Manifest.permission.CAMERA
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) { l += Manifest.permission.ACCESS_FINE_LOCATION; l += Manifest.permission.ACCESS_COARSE_LOCATION }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) l += Manifest.permission.POST_NOTIFICATIONS
        return l
    }

    private fun resumeAll() {
        val missing = missingPerms()
        if (missing.isNotEmpty() && !permAsked) { permLauncher.launch(missing.toTypedArray()); return }
        hub.start()
        startNet()
        if (monitoring && granted(Manifest.permission.CAMERA)) bindCamera()
        b.root.keepScreenOn = monitoring
        ui.removeCallbacks(ticker); ui.post(ticker)
    }

    // ---------------------------------------------------------------- camera + analysis

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val p = future.get(); provider = p
                val aspect = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                val preview = Preview.Builder()
                    .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
                    .build().also { it.setSurfaceProvider(b.previewView.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder().setAspectRatioStrategy(aspect)
                            .setResolutionStrategy(ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(analysisExec) { analyze(it) }
                p.unbindAll()
                val cam = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                camera = cam
                readFov(cam); applyZoom()
                cameraState = "Active"
            } catch (e: Exception) {
                cameraState = "Error: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun readFov(cam: Camera) {
        try {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val focal = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val size = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (focal != null && size != null && focal > 0f) {
                // portrait: the horizontal axis of the picture is the sensor's short side
                baseHfovDeg = Math.toDegrees(2 * atan(min(size.width, size.height) / (2.0 * focal)))
            }
        } catch (_: Exception) { }
    }

    private fun applyZoom() {
        val cam = camera ?: return
        val max = cam.cameraInfo.zoomState.value?.maxZoomRatio ?: 1f
        cam.cameraControl.setZoomRatio(zoom.coerceIn(1f, max))
    }

    private fun hfovDeg(): Double = if (prefs.fov > 0) prefs.fov.toDouble() else baseHfovDeg

    private fun analyze(proxy: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            val det = detector
            if (!monitoring || det == null || now - lastRun < 100) return
            lastRun = now
            var bmp = proxy.toBitmap()
            val rot = proxy.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix(); m.postRotate(rot.toFloat())
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }
            val t0 = SystemClock.elapsedRealtime()
            val raw = det.detect(bmp)
            inferMs = SystemClock.elapsedRealtime() - t0
            process(det, raw, bmp, now)
            frames++
            if (now - fpsT >= 1000) { fps = frames * 1000f / (now - fpsT); frames = 0; fpsT = now }
        } catch (t: Throwable) {
            lastError = t.message ?: t.javaClass.simpleName
        } finally {
            proxy.close()
        }
    }

    private fun process(det: Detector, raw: List<Det>, bmp: Bitmap, now: Long) {
        val tanH = tan(Math.toRadians(hfovDeg() / 2)) / zoom
        val tanV = tanH * 4.0 / 3.0
        val obs = ArrayList<Obs>()
        for (d in raw) {
            if (d.score < prefs.minScore) continue
            val cls = classify(d.label)
            if (!det.isCustom && cls == ObjClass.OTHER) continue   // built-in COCO model: only airplane / bird / kite matter
            val ang = hub.ray(d.box.centerX(), d.box.centerY(), tanH, tanV)
            if (prefs.skyOnly && ang != null && ang.second < -2.0) continue
            obs += Obs(d, cls, ang?.first, ang?.second)
        }
        tracker.update(obs, now).forEach { engine.finish(it) }
        val tracks = tracker.active()
        val list = if (prefs.adsb) adsb.aircraft else emptyList()
        engine.compassNote = "compass accuracy ${hub.accuracyText()}"
        engine.evaluate(tracks, list, prefs.adsb && adsb.isFresh(), bmp, now)

        val shown = tracks.filter { it.hits >= 2 && !(it.cls == ObjClass.BIRD && prefs.ignoreBirds) }
        val items = shown.map {
            val name = it.adsb?.let { a -> " ≈" + a.callsign.ifEmpty { a.hex } } ?: ""
            OvItem(RectF(it.box), "#${it.id} ${it.cls.title.uppercase(Locale.US)} ${(it.score * 100).toInt()}%$name", levelColor(it))
        }
        val vis = shown.filter { !it.az.isNaN() }.map { RadarPt(it.az, it.el, "#${it.id}", levelColor(it), true) }
        val ext = list.filter { it.elev > -1.0 }.map { RadarPt(it.bearing, it.elev, it.callsign.ifEmpty { it.hex }, Color.CYAN, false) }
        val hd = hub.cameraDirection()?.first
        val fovEff = Math.toDegrees(2 * atan(tanH))
        runOnUiThread {
            b.overlay.set(items)
            b.miniRadar.update(hd, fovEff, vis + ext)
            b.bigRadar.update(hd, fovEff, vis + ext)
        }
    }

    private fun levelColor(t: Track): Int = when {
        t.erratic || (t.speed > prefs.speedThr && t.adsb == null) -> Level.WARNING.color
        t.adsb != null -> Level.INFO.color
        t.cls == ObjClass.AIRCRAFT || t.cls == ObjClass.HELICOPTER -> Level.INFO.color
        else -> Level.CAUTION.color
    }

    // ---------------------------------------------------------------- ADS-B polling

    private fun startNet() {
        netTask?.cancel(false)
        netTask = netExec.scheduleWithFixedDelay({
            try {
                if (!prefs.adsb) return@scheduleWithFixedDelay
                val loc = hub.location ?: return@scheduleWithFixedDelay
                adsb.poll(loc.latitude, loc.longitude, if (loc.hasAltitude()) loc.altitude else 0.0, prefs.radiusKm)
                engine.evaluateAdsb(adsb.aircraft, System.currentTimeMillis())
            } catch (_: Throwable) { }
        }, 0, 5, TimeUnit.SECONDS)
    }

    // ---------------------------------------------------------------- alerts + notifications

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ss_info", "Info alerts", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel("ss_warn", "Warnings", NotificationManager.IMPORTANCE_HIGH))
    }

    private val hideBanner = Runnable { b.alertBanner.visibility = View.GONE }

    private fun onAlert(r: AlertRec) {
        b.alertBanner.text = "${r.level.name} · ${r.cls}" + (if (r.confidence >= 0) " · ${(r.confidence * 100).toInt()}%" else "") + "\n${r.direction}"
        b.alertBanner.setBackgroundColor(r.level.color)
        b.alertBanner.visibility = View.VISIBLE
        ui.removeCallbacks(hideBanner); ui.postDelayed(hideBanner, 10_000)
        if (b.pageLogs.visibility == View.VISIBLE) refreshLogs()
        if (!prefs.notify) return
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) return
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val high = r.level == Level.WARNING || r.level == Level.CRITICAL
        val n = NotificationCompat.Builder(this, if (high) "ss_warn" else "ss_info")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("${r.level.name}: ${r.cls}")
            .setContentText(r.direction)
            .setStyle(NotificationCompat.BigTextStyle().bigText(r.direction + "\n" + r.explanation))
            .setContentIntent(pi).setAutoCancel(true)
            .setPriority(if (high) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
            .build()
        try { NotificationManagerCompat.from(this).notify((r.timeMs % Int.MAX_VALUE).toInt(), n) } catch (_: SecurityException) { }
    }

    // ---------------------------------------------------------------- UI: navigation / live

    private fun setupNav() {
        b.nav.setOnItemSelectedListener {
            b.pageLive.visibility = if (it.itemId == R.id.nav_live) View.VISIBLE else View.GONE
            b.pageRadar.visibility = if (it.itemId == R.id.nav_radar) View.VISIBLE else View.GONE
            b.pageLogs.visibility = if (it.itemId == R.id.nav_logs) View.VISIBLE else View.GONE
            b.pageStatus.visibility = if (it.itemId == R.id.nav_status) View.VISIBLE else View.GONE
            b.pageSettings.visibility = if (it.itemId == R.id.nav_settings) View.VISIBLE else View.GONE
            if (it.itemId == R.id.nav_logs) refreshLogs()
            true
        }
    }

    private fun setupLive() {
        b.zoomBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                zoom = 1f + p / 10f
                b.zoomLabel.text = String.format(Locale.US, "Zoom %.1fx (helps with small, distant objects)", zoom)
                if (fromUser) applyZoom()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        b.zoomLabel.text = "Zoom 1.0x (helps with small, distant objects)"
        b.monitorBtn.setOnClickListener {
            monitoring = !monitoring
            b.monitorBtn.text = if (monitoring) "PAUSE MONITORING" else "RESUME MONITORING"
            if (monitoring) {
                resumeAll()
            } else {
                provider?.unbindAll(); camera = null; cameraState = "Paused"
                tracker.flush().forEach { engine.finish(it) }
                b.overlay.set(emptyList()); b.root.keepScreenOn = false
            }
        }
        b.btnGrant.setOnClickListener {
            val missing = missingPerms()
            val canAsk = missing.any { shouldShowRequestPermissionRationale(it) } || !permAsked
            if (canAsk && missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
            else startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private val ticker = object : Runnable {
        override fun run() { refreshHud(); refreshStatus(); refreshLiveMessage(); ui.postDelayed(this, 1000) }
    }

    private fun refreshLiveMessage() {
        val camOk = granted(Manifest.permission.CAMERA)
        val msg: String? = when {
            !camOk -> "Camera permission is required for visual detection."
            detectorError != null -> "The AI model could not be loaded:\n$detectorError\n\nRebuild the app with internet access so the model file can be downloaded."
            cameraState.startsWith("Error") -> "Camera problem: $cameraState"
            !monitoring -> "Monitoring paused."
            detector == null -> "Loading AI model…"
            else -> null
        }
        b.msgBox.visibility = if (msg == null) View.GONE else View.VISIBLE
        b.liveMsg.text = msg ?: ""
        b.btnGrant.visibility = if (missingPerms().isNotEmpty() && (!camOk || permAsked)) View.VISIBLE else View.GONE
    }

    private fun refreshHud() {
        val loc = hub.location
        val gps = if (loc == null) "GPS: no fix" else "GPS ±${loc.accuracy.toInt()}m"
        val dir = hub.cameraDirection()
        val hdg = if (dir == null) "HDG n/a" else String.format(Locale.US, "HDG %03d° %s  EL %+d°", dir.first.toInt(), Geo.cardinal(dir.first), dir.second.toInt())
        val ad = if (!prefs.adsb) "ADS-B off" else if (adsb.isFresh()) "ADS-B ${adsb.aircraft.size} ac" else "ADS-B no data"
        b.hud.text = "$gps | $hdg\n$ad | ${String.format(Locale.US, "%.1f", fps)} fps | AI ${inferMs} ms"
    }

    private fun refreshStatus() {
        if (b.pageStatus.visibility != View.VISIBLE) return
        val loc = hub.location
        val dir = hub.cameraDirection()
        val ago = { ms: Long -> if (ms <= 0) "never" else "${(System.currentTimeMillis() - ms) / 1000}s ago" }
        val sb = StringBuilder()
        sb.append("CAMERA\n  state: $cameraState\n  analysis: ${String.format(Locale.US, "%.1f", fps)} fps, inference $inferMs ms\n")
        sb.append("  field of view: ${String.format(Locale.US, "%.0f", hfovDeg())}° (${if (prefs.fov > 0) "manual" else "auto"}), zoom ${String.format(Locale.US, "%.1f", zoom)}x\n\n")
        sb.append("AI MODEL\n  ${detector?.modelName ?: (detectorError?.let { "FAILED: $it" } ?: "loading")}\n\n")
        sb.append("GPS\n")
        if (loc == null) sb.append("  no fix yet (${if (hub.hasLocationPermission()) "waiting for signal - go near a window/outside" else "permission not granted"})\n\n")
        else sb.append(String.format(Locale.US, "  %.5f, %.5f  ±%d m\n  altitude %.0f m, fix %s via %s\n\n", loc.latitude, loc.longitude, loc.accuracy.toInt(), loc.altitude, ago(hub.locTimeMs), loc.provider))
        sb.append("COMPASS / ORIENTATION\n")
        if (!hub.hasCompass) sb.append("  no rotation-vector sensor on this phone: bearings unavailable\n\n")
        else sb.append("  " + (dir?.let { String.format(Locale.US, "heading %.0f° %s (true north), elevation %+.0f°", it.first, Geo.cardinal(it.first), it.second) } ?: "no reading") +
            "\n  accuracy: ${hub.accuracyText()}" + (hub.headingAccDeg?.let { String.format(Locale.US, " (~±%.0f°)", it) } ?: "") + "\n\n")
        sb.append("EXTERNAL AIRCRAFT DATA (ADS-B, not camera)\n")
        sb.append("  " + when {
            !prefs.adsb -> "disabled in settings"
            adsb.lastOkMs == 0L -> "no data yet" + (adsb.lastError?.let { " - $it" } ?: if (loc == null) " (waiting for GPS)" else "")
            else -> "${adsb.source}: ${adsb.aircraft.size} aircraft within ${prefs.radiusKm} km, updated ${ago(adsb.lastOkMs)}" + (adsb.lastError?.let { "\n  last error: $it" } ?: "")
        } + "\n\n")
        sb.append("ALERTS RECORDED: ${store.alertList().size}   DETECTIONS RECORDED: ${store.detList().size}\n")
        lastError?.let { sb.append("\nLAST PIPELINE ERROR: $it\n") }
        b.statusText.text = sb.toString()
    }

    // ---------------------------------------------------------------- UI: history

    private class Row(val title: String, val body: String, val color: Int, val onClick: () -> Unit)
    private var rows: List<Row> = emptyList()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(i: Int) = rows[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, v: View?, p: ViewGroup?): View {
            val r = rows[i]
            val tv = (v as? TextView) ?: TextView(this@MainActivity).apply {
                setPadding(32, 24, 32, 24); setTextColor(0xFFD6E3D8.toInt()); textSize = 13f
            }
            val s = android.text.SpannableStringBuilder(r.title + "\n")
            s.setSpan(android.text.style.ForegroundColorSpan(r.color), 0, r.title.length, 0)
            s.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, r.title.length, 0)
            s.append(r.body)
            tv.text = s
            return tv
        }
    }

    private fun setupLogs() {
        b.logList.adapter = adapter
        b.logList.setOnItemClickListener { _, _, i, _ -> rows.getOrNull(i)?.onClick?.invoke() }
        b.logToggle.check(R.id.btnAlerts)
        b.logToggle.addOnButtonCheckedListener { _, id, checked ->
            if (checked) { logMode = if (id == R.id.btnAlerts) 0 else 1; refreshLogs() }
        }
    }

    private fun refreshLogs() {
        rows = if (logMode == 0) store.alertList().map { a ->
            Row("${a.level.name} · ${a.cls}", "${timeFmt.format(Date(a.timeMs))}\n${a.method}" +
                (if (a.confidence >= 0) " · confidence ${(a.confidence * 100).toInt()}%" else "") + "\n${a.direction}", a.level.color) { showAlert(a) }
        } else store.detList().map { d ->
            val dur = (d.endMs - d.startMs) / 1000
            Row("${d.cls} · ${(d.maxScore * 100).toInt()}%", "${timeFmt.format(Date(d.startMs))} (${dur}s)\nlabel: ${d.label}" +
                (if (!d.az.isNaN()) String.format(Locale.US, "\nbearing %.0f° %s, elevation %.0f°", d.az, Geo.cardinal(d.az), d.el) else "") +
                "\n${d.motion}" + (d.adsb?.let { "\nmatched ADS-B: $it" } ?: ""), 0xFF7CFC8A.toInt()) { }
        }
        adapter.notifyDataSetChanged()
        b.logEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showAlert(a: AlertRec) {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 24, 40, 8) }
        a.shot?.let {
            val f = File(store.shots, it)
            if (f.exists()) col.addView(ImageView(this).apply {
                setImageBitmap(BitmapFactory.decodeFile(f.path)); adjustViewBounds = true
            })
        }
        col.addView(TextView(this).apply {
            text = "${timeFmt.format(Date(a.timeMs))}\nMethod: ${a.method}\nClassification: ${a.cls} (${a.label})\n" +
                "Confidence: ${if (a.confidence >= 0) "${(a.confidence * 100).toInt()}%" else "n/a (transponder data)"}\n" +
                "Direction: ${a.direction}\n\n${a.explanation}"
            setTextColor(0xFFD6E3D8.toInt()); textSize = 13f; setPadding(0, 16, 0, 0)
        })
        AlertDialog.Builder(this).setTitle(a.level.name).setView(ScrollView(this).apply { addView(col) })
            .setPositiveButton("Close", null).show()
    }

    // ---------------------------------------------------------------- UI: settings

    private fun seek(sb: SeekBar, initial: Int, onChange: (Int, Boolean) -> Unit) {
        sb.progress = initial; onChange(initial, false)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { onChange(p, u) }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
    }

    private fun setupSettings() {
        seek(b.sbConf, (prefs.minScore * 100).toInt() - 20) { p, u ->
            b.tvConf.text = "Minimum detection confidence: ${20 + p}%"; if (u) prefs.minScore = (20 + p) / 100f
        }
        seek(b.sbSpeed, prefs.speedThr - 5) { p, u ->
            b.tvSpeed.text = "\"Unusual movement\" threshold: ${5 + p}°/s"; if (u) prefs.speedThr = 5 + p
        }
        seek(b.sbFov, if (prefs.fov == 0) 0 else prefs.fov - 39) { p, u ->
            b.tvFov.text = if (p == 0) "Camera field of view: automatic" else "Camera field of view: ${39 + p}° (manual)"
            if (u) prefs.fov = if (p == 0) 0 else 39 + p
        }
        seek(b.sbRadius, prefs.radiusKm / 10 - 1) { p, u ->
            b.tvRadius.text = "ADS-B search radius: ${(p + 1) * 10} km"; if (u) prefs.radiusKm = (p + 1) * 10
        }
        b.swAdsb.isChecked = prefs.adsb; b.swAdsb.setOnCheckedChangeListener { _, v -> prefs.adsb = v }
        b.swBirds.isChecked = prefs.ignoreBirds; b.swBirds.setOnCheckedChangeListener { _, v -> prefs.ignoreBirds = v }
        b.swSky.isChecked = prefs.skyOnly; b.swSky.setOnCheckedChangeListener { _, v -> prefs.skyOnly = v }
        b.swShots.isChecked = prefs.shots; b.swShots.setOnCheckedChangeListener { _, v -> prefs.shots = v }
        b.swNotify.isChecked = prefs.notify; b.swNotify.setOnCheckedChangeListener { _, v -> prefs.notify = v }
        b.btnClear.setOnClickListener {
            AlertDialog.Builder(this).setMessage("Delete all alert history, detection history and screenshots?")
                .setPositiveButton("Delete") { _, _ -> store.clear(); refreshLogs() }
                .setNegativeButton("Cancel", null).show()
        }
    }
}
