package app.skyshield

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

class OvItem(val box: RectF, val text: String, val color: Int)

class OverlayView(c: Context, a: AttributeSet?) : View(c, a) {
    @Volatile private var items: List<OvItem> = emptyList()
    private val d = resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12f * d; color = Color.BLACK; typeface = Typeface.DEFAULT_BOLD }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun set(list: List<OvItem>) { items = list; postInvalidate() }

    override fun onDraw(canvas: Canvas) {
        for (it in items) {
            val r = RectF(it.box.left * width, it.box.top * height, it.box.right * width, it.box.bottom * height)
            stroke.color = it.color; canvas.drawRect(r, stroke)
            val tw = txt.measureText(it.text) + 8 * d; val th = 18 * d
            val top = if (r.top - th < 0) r.bottom else r.top - th
            bg.color = it.color
            canvas.drawRect(r.left, top, r.left + tw, top + th, bg)
            canvas.drawText(it.text, r.left + 4 * d, top + th - 5 * d, txt)
        }
    }
}
