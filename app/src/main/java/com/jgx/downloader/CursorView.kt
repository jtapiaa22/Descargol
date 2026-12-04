package com.jgx.downloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Puntero tipo mouse que se dibuja sobre el navegador y se mueve con las flechas del control. */
class CursorView(ctx: Context) : View(ctx) {

    var cx = 0f
        private set
    var cy = 0f
        private set
    private var placed = false

    private val d = ctx.resources.displayMetrics.density
    private val arrow = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(12, 24, 58); style = Paint.Style.STROKE; strokeWidth = 2f * d; strokeJoin = Paint.Join.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 61, 165, 255) }
    private var pressed = false

    init {
        isClickable = false
        isFocusable = false
        // flecha clásica de mouse, punta en (0,0)
        val s = d * 1.15f
        arrow.moveTo(0f, 0f)
        arrow.lineTo(0f, 20f * s)
        arrow.lineTo(5f * s, 15.5f * s)
        arrow.lineTo(8.5f * s, 23f * s)
        arrow.lineTo(11.5f * s, 21.5f * s)
        arrow.lineTo(8f * s, 14.5f * s)
        arrow.lineTo(14f * s, 14.5f * s)
        arrow.close()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        if (!placed || cx > w || cy > h) { cx = w / 2f; cy = h / 2f; placed = true }
    }

    /** Mueve el puntero; devuelve cuánto se pasó del borde (para hacer scroll de la página). */
    fun moveBy(dx: Float, dy: Float): Pair<Float, Float> {
        val nx = cx + dx
        val ny = cy + dy
        val maxX = width - 1f
        val maxY = height - 1f
        cx = nx.coerceIn(0f, maxX)
        cy = ny.coerceIn(0f, maxY)
        invalidate()
        return (nx - cx) to (ny - cy)
    }

    fun flashPress() {
        pressed = true; invalidate()
        postDelayed({ pressed = false; invalidate() }, 160)
    }

    override fun onDraw(c: Canvas) {
        c.save()
        c.translate(cx, cy)
        c.drawCircle(0f, 0f, (if (pressed) 16f else 10f) * d, glow)
        c.drawPath(arrow, fill)
        c.drawPath(arrow, edge)
        c.restore()
    }
}
