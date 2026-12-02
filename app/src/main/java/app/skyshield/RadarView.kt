package app.skyshield

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import kotlin.math.*

class RadarPt(val az: Double, val el: Double, val label: String, val color: Int, val visual: Boolean)

/** Sky plot: centre = straight up, outer ring = horizon, heading-up. */
class RadarView(c: Context, a: AttributeSet?) : View(c, a) {
    @Volatile private var heading: Double? = null
    @Volatile private var fov = 65.0
    @Volatile private var pts: List<RadarPt> = emptyList()
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d; color = 0x667CFC8A }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val wedge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0x227CFC8A }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD6E3D8.toInt(); textSize = 10f * d }
    private val bgP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xAA0B0F0C.toInt() }

    fun update(heading: Double?, fovDeg: Double, points: List<RadarPt>) {
        this.heading = heading; fov = fovDeg; pts = points; postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val rad = min(width, height) / 2f * 0.86f
        val hd = heading ?: 0.0
        canvas.drawCircle(cx, cy, rad * 1.04f, bgP)
        for (el in intArrayOf(0, 30, 60)) canvas.drawCircle(cx, cy, rad * (90 - el) / 90f, line)
        canvas.drawLine(cx - rad, cy, cx + rad, cy, line); canvas.drawLine(cx, cy - rad, cx, cy + rad, line)
        if (heading != null) {
            canvas.drawArc(RectF(cx - rad, cy - rad, cx + rad, cy + rad), (-90 - fov / 2).toFloat(), fov.toFloat(), true, wedge)
        }
        for ((name, b) in listOf("N" to 0.0, "E" to 90.0, "S" to 180.0, "W" to 270.0)) {
            val th = Math.toRadians(b - hd)
            canvas.drawText(name, (cx + (rad + 8 * d) * sin(th)).toFloat() - 4 * d, (cy - (rad + 8 * d) * cos(th)).toFloat() + 4 * d, txt)
        }
        for (p in pts) {
            val th = Math.toRadians(p.az - hd)
            val r = rad * (90 - p.el.coerceIn(0.0, 90.0)) / 90.0
            val x = (cx + r * sin(th)).toFloat(); val y = (cy - r * cos(th)).toFloat()
            if (p.visual) {
                fill.color = p.color; canvas.drawCircle(x, y, 6 * d, fill)
            } else {
                line.color = 0xFF4FC3F7.toInt(); line.strokeWidth = 1.5f * d
                val path = Path().apply { moveTo(x, y - 6 * d); lineTo(x + 5 * d, y + 4 * d); lineTo(x - 5 * d, y + 4 * d); close() }
                canvas.drawPath(path, line); line.color = 0x667CFC8A; line.strokeWidth = 1f * d
                if (width > 400 * d / 2) canvas.drawText(p.label, x + 7 * d, y + 3 * d, txt)
            }
        }
    }
}
