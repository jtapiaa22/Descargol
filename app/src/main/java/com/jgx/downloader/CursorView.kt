package com.jgx.downloader

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

/** Puntero (una pelota de fútbol) que se dibuja sobre el navegador y se mueve con las flechas del control. */
class CursorView(ctx: Context) : View(ctx) {

    var cx = 0f
        private set
    var cy = 0f
        private set
    private var placed = false

    private val d = ctx.resources.displayMetrics.density
    private val ball = ctx.getDrawable(R.drawable.cursor_ball)!!
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(90, 61, 165, 255) }
    private var pressed = false

    init {
        isClickable = false
        isFocusable = false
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

    /** La pelota se dibuja centrada: el clic cae justo en el medio. */
    override fun onDraw(c: Canvas) {
        val r = (if (pressed) 12f else 15f) * d
        c.drawCircle(cx, cy, r + 7f * d, glow)
        ball.setBounds((cx - r).toInt(), (cy - r).toInt(), (cx + r).toInt(), (cy + r).toInt())
        ball.draw(c)
    }
}
