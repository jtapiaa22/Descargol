package com.jgx.downloader

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.sin

/**
 * Mini animación del logo: la pelota rebota y cae en la bandeja de descarga.
 * Dibujada a mano con Canvas, así que no suma imágenes al APK.
 */
class LoaderView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private val navy = Color.rgb(12, 24, 58)
    private val blue = Color.rgb(61, 165, 255)
    private val blueLight = Color.rgb(150, 200, 255)

    private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tray = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(244, 247, 255) }
    private val dark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = navy }
    private val seam = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = navy; style = Paint.Style.STROKE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = blueLight; style = Paint.Style.STROKE }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }

    private val rect = RectF()
    private val path = Path()
    private val clip = Path()
    private var t = 0f

    /**
     * Se redibuja como mucho 30 veces por segundo (20 en equipos con poca memoria): se ve igual de fluido y
     * deja más procesador libre para la descarga en TV Box lentos. La pelota avanza según el tiempo, no por cuadro.
     */
    private val frameMs = if ((ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true) 50L else 33L
    private var lastFrame = 0L

    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 950
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastFrame < frameMs) return@addUpdateListener
            lastFrame = now
            t = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) anim.start()
    }

    override fun onDetachedFromWindow() {
        anim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!isAttachedToWindow) return
        if (visibility == VISIBLE && isShown) { if (!anim.isStarted) anim.start() } else anim.cancel()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        bg.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), Color.rgb(16, 32, 74), Color.rgb(8, 16, 38), Shader.TileMode.CLAMP)
    }

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        c.save()
        c.translate((width - s) / 2f, (height - s) / 2f)

        // fondo
        rect.set(0f, 0f, s, s)
        c.drawRoundRect(rect, s * 0.24f, s * 0.24f, bg)

        // movimiento: parábola (0 = apoyada en la bandeja, 1 = arriba)
        val h = 1f - (2f * t - 1f) * (2f * t - 1f)
        val r = s * 0.165f
        val cx = s * 0.5f
        val yTop = s * 0.27f
        val yBot = s * 0.555f
        val cy = yBot - h * (yBot - yTop)
        val squash = if (h < 0.1f) (0.1f - h) * 1.6f else 0f

        // sombra sobre la bandeja: crece cuando la pelota baja
        shadow.alpha = (40 + 60 * (1f - h)).toInt()
        val sw = r * (0.6f + 0.5f * (1f - h))
        rect.set(cx - sw, s * 0.715f - r * 0.12f, cx + sw, s * 0.715f + r * 0.12f)
        c.drawOval(rect, shadow)

        // bandeja: brilla un instante cuando la pelota cae
        tray.strokeWidth = s * 0.075f
        tray.color = if (squash > 0f) blendColor(blue, Color.WHITE, squash * 3f) else blue
        path.reset()
        path.moveTo(s * 0.25f, s * 0.6f)
        path.lineTo(s * 0.25f, s * 0.75f)
        path.lineTo(s * 0.75f, s * 0.75f)
        path.lineTo(s * 0.75f, s * 0.6f)
        c.drawPath(path, tray)

        // pelota
        c.save()
        c.translate(cx, cy + r * squash * 0.5f)
        c.scale(1f + squash, 1f - squash)
        c.rotate(t * 200f)
        drawBall(c, r)
        c.restore()

        c.restore()
    }

    private fun drawBall(c: Canvas, r: Float) {
        c.drawCircle(0f, 0f, r, white)
        c.save()
        clip.reset(); clip.addCircle(0f, 0f, r, Path.Direction.CW)
        c.clipPath(clip)
        val pr = r * 0.31f
        val rot = (-Math.PI / 2).toFloat()
        pentagon(c, 0f, 0f, pr, rot)
        seam.strokeWidth = r * 0.09f
        for (k in 0 until 5) {
            val a = rot + k * 2f * Math.PI.toFloat() / 5f
            c.drawLine(pr * cos(a), pr * sin(a), r * cos(a), r * sin(a), seam)
            val m = a + Math.PI.toFloat() / 5f
            pentagon(c, r * 0.97f * cos(m), r * 0.97f * sin(m), r * 0.27f, m + Math.PI.toFloat())
        }
        c.restore()
        ring.strokeWidth = r * 0.08f
        c.drawCircle(0f, 0f, r, ring)
    }

    private fun pentagon(c: Canvas, x: Float, y: Float, rad: Float, rot: Float) {
        path.reset()
        for (k in 0 until 5) {
            val a = rot + k * 2f * Math.PI.toFloat() / 5f
            val px = x + rad * cos(a); val py = y + rad * sin(a)
            if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        path.close()
        c.drawPath(path, dark)
    }

    private fun blendColor(a: Int, b: Int, f: Float): Int {
        val k = f.coerceIn(0f, 1f)
        return Color.rgb(
            (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
        )
    }
}
