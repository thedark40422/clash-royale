package app.skyshield

import android.content.Context
import org.json.JSONObject
import java.io.File

class Store(ctx: Context) {
    private val aFile = File(ctx.filesDir, "alerts.jsonl")
    private val dFile = File(ctx.filesDir, "detections.jsonl")
    val shots = File(ctx.filesDir, "shots").apply { mkdirs() }
    private val alerts = ArrayList<AlertRec>()   // newest first
    private val dets = ArrayList<DetRec>()       // newest first
    private val max = 300

    init {
        runCatching { aFile.readLines().forEach { if (it.isNotBlank()) alerts.add(0, AlertRec.from(JSONObject(it))) } }
        runCatching { dFile.readLines().forEach { if (it.isNotBlank()) dets.add(0, DetRec.from(JSONObject(it))) } }
    }

    @Synchronized fun addAlert(a: AlertRec) {
        alerts.add(0, a); runCatching { aFile.appendText(a.toJson().toString() + "\n") }
        if (alerts.size > max) { while (alerts.size > max) alerts.removeAt(alerts.size - 1); rewrite() }
    }

    @Synchronized fun addDetection(d: DetRec) {
        dets.add(0, d); runCatching { dFile.appendText(d.toJson().toString() + "\n") }
        if (dets.size > max) { while (dets.size > max) dets.removeAt(dets.size - 1); rewrite() }
    }

    private fun rewrite() {
        runCatching { aFile.writeText(alerts.reversed().joinToString("") { it.toJson().toString() + "\n" }) }
        runCatching { dFile.writeText(dets.reversed().joinToString("") { it.toJson().toString() + "\n" }) }
    }

    @Synchronized fun alertList(): List<AlertRec> = alerts.toList()
    @Synchronized fun detList(): List<DetRec> = dets.toList()

    @Synchronized fun clear() {
        alerts.clear(); dets.clear()
        aFile.delete(); dFile.delete()
        shots.listFiles()?.forEach { it.delete() }
    }
}
