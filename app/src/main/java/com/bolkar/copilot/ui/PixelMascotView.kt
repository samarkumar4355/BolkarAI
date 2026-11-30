package com.bolkar.copilot.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/** Tiny code-drawn sprite: no bitmap decoding, network assets, or idle animation loop. */
class PixelMascotView(context: Context) : View(context) {
    var spriteSizeDp = 48
        set(value) { field = value; invalidate() }
    private val paint = Paint().apply { isAntiAlias = false }
    var mood: String = "idle"
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val unit = minOf(width.toFloat(), height.toFloat(), spriteSizeDp * resources.displayMetrics.density) / 18f
        val left = (width - unit * 16) / 2
        val top = (height - unit * 16) / 2
        fun block(x: Int, y: Int, w: Int, h: Int, color: String) {
            paint.color = Color.parseColor(color)
            canvas.drawRect(left + x * unit, top + y * unit,
                left + (x + w) * unit, top + (y + h) * unit, paint)
        }
        val body = when (mood) {
            "listening" -> "#B8EDDB"
            "thinking" -> "#FFE2A8"
            "error" -> "#FFC5D0"
            else -> "#D8CAFF"
        }
        block(3, 16, 10, 1, "#E3DCEC")
        block(0, 9, 3, 3, "#53416F")
        block(13, 8, 3, 3, "#53416F")
        block(1, 9, 2, 2, body)
        block(13, 8, 2, 2, body)
        block(3, 4, 10, 10, "#53416F")
        block(2, 6, 12, 6, "#53416F")
        block(4, 3, 8, 12, "#53416F")
        block(4, 4, 8, 10, body)
        block(3, 6, 10, 6, body)
        block(5, 1, 2, 3, "#53416F")
        block(9, 1, 2, 3, "#53416F")
        block(5, 2, 1, 3, body)
        block(10, 2, 1, 3, body)
        block(5, 7, 2, 2, "#392C50")
        block(9, 7, 2, 2, "#392C50")
        block(5, 7, 1, 1, "#FFFFFF")
        block(9, 7, 1, 1, "#FFFFFF")
        block(4, 10, 2, 1, "#F2A9BE")
        block(10, 10, 2, 1, "#F2A9BE")
        block(7, 10, 2, if (mood == "speaking") 2 else 1, "#73547E")
        block(5, 14, 2, 2, "#53416F")
        block(9, 14, 2, 2, "#53416F")
        block(6, 12, 1, 1, "#FFFFFF")
        block(8, 12, 1, 1, "#FFFFFF")
        block(7, 13, 1, 1, "#FFFFFF")
    }
}
