package app.skyshield

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/** Largest 3:4 (portrait) box that fits, so the camera preview and the overlay line up exactly. */
class FitBox(c: Context, a: AttributeSet?) : FrameLayout(c, a) {
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val maxW = MeasureSpec.getSize(wSpec); val maxH = MeasureSpec.getSize(hSpec)
        val w = minOf(maxW, maxH * 3 / 4); val h = w * 4 / 3
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}
