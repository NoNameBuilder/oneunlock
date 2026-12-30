package dev.oneunlock.app.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import dev.oneunlock.app.R

class DottedLeaderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.oneunlock_dotted)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val radius = 1.1f * d
        val step = 5f * d
        val cy = height / 2f
        var x = radius
        while (x <= width - radius) {
            canvas.drawCircle(x, cy, radius, paint)
            x += step
        }
    }
}
