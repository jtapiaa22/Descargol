package com.jgx.downloader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.view.View
import android.widget.Toast
import java.io.File
import java.util.Locale

object Ui {
    /**
     * Desde Android 15 la app se dibuja debajo de la barra de estado y la de navegación, y el teclado ya no
     * achica la ventana: se deja ese espacio como margen del contenido. Llamar después de setContentView.
     */
    fun fitSystemBars(act: Activity) {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val content = act.findViewById<View>(android.R.id.content)
        content.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            android.view.WindowInsets.CONSUMED
        }
    }

    fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    fun dp(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    /** Pequeño "zoom" al enfocar con el control remoto. */
    /**
     * Agranda un poco la vista que tiene el foco (TV). En botones anchos el aumento se limita a unos dp
     * por lado, y se desactiva el recorte de los contenedores para que el borde no quede cortado.
     */
    fun zoomOnFocus(vararg views: View, scale: Float = 1.05f) {
        for (v in views) {
            v.setOnFocusChangeListener { x, has ->
                val dens = x.resources.displayMetrics.density
                var s = 1f
                if (has) {
                    unclipParents(x)
                    val maxGrow = 6f * dens * 2 // px extra en total (6dp por lado)
                    s = if (x.width > 0) minOf(scale, 1f + maxGrow / x.width) else scale
                }
                x.animate().scaleX(s).scaleY(s).translationZ(if (has) 2f * dens else 0f).setDuration(120).start()
            }
        }
    }

    private fun unclipParents(v: View) {
        var p = v.parent
        while (p is android.view.ViewGroup) {
            p.clipChildren = false
            p.clipToPadding = false
            p = p.parent
        }
    }

    fun size(bytes: Long): String {
        if (bytes < 0) return "?"
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB")
        var v = bytes / 1024.0
        var i = 0
        while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
        return String.format(Locale.US, if (v < 10) "%.1f %s" else "%.0f %s", v, units[i])
    }

    fun ago(time: Long): String =
        DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

    fun duration(sec: Long): String = if (sec >= 3600) String.format(Locale.US, "%d:%02d:%02d", sec / 3600, sec / 60 % 60, sec % 60)
    else String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)

    fun openFile(act: Activity, f: File) {
        if (f.name.endsWith(".apk", true)) {
            Installer.install(act, f); return
        }
        try {
            act.startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(ApkProvider.uriFor(f), ApkProvider.mime(f.name))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            )
        } catch (_: Exception) {
            toast(act, "No hay ninguna app para abrir este tipo de archivo")
        }
    }

    fun launchApp(act: Activity, pkg: String) {
        val pm = act.packageManager
        val i = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
        if (i == null) toast(act, "La app no tiene pantalla de inicio")
        else try { act.startActivity(i) } catch (_: Exception) { toast(act, "No se pudo abrir la app") }
    }
}
