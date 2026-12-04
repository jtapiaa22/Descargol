package com.jgx.downloader

import android.content.Context
import org.json.JSONObject

/**
 * Busca versiones nuevas en las Releases del repo público de GitHub.
 * Una release sirve si su tag es vX.Y.Z y trae un .apk adjunto (firmado con la misma clave).
 */
object Updater {
    const val REPO = "jtapiaa22/Descargol"
    private const val PREFS = "jgx"
    private const val CHECK_EVERY_MS = 12L * 60 * 60 * 1000

    class Release(val version: String, val notes: String, val apkUrl: String, val size: Long)

    fun currentVersion(ctx: Context): String =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0" } catch (_: Exception) { "0" }

    /** Nombre fijo del APK en cada release (lo sube scripts/publicar.ps1). */
    private const val APK_NAME = "Descargol.apk"

    /**
     * Devuelve la release si es más nueva que la instalada; null si ya estamos al día. Lanza excepción si falla la red.
     *
     * No usa la API de GitHub como camino principal: sin cuenta permite solo 60 consultas por hora por IP,
     * y muchos proveedores comparten una IP entre miles de clientes. En cambio mira a qué tag redirige
     * github.com/…/releases/latest, que no tiene ese límite. La API queda como respaldo.
     */
    fun check(ctx: Context): Release? {
        val version = try { latestTag() } catch (_: Exception) { null } ?: return checkViaApi(ctx)
        markChecked(ctx)
        if (version.isEmpty()) throw Net.HttpError(404) // el repo todavía no tiene releases
        if (compare(version, currentVersion(ctx)) <= 0) return null
        val notes = try {
            Net.getText("https://raw.githubusercontent.com/$REPO/main/docs/novedades/v$version.md").first.trim()
        } catch (_: Exception) {
            ""
        }
        return Release(version, notes, "https://github.com/$REPO/releases/download/v$version/$APK_NAME", 0)
    }

    /**
     * Versión de la última release según la redirección de /releases/latest ("1.0.3").
     * "" si no hay releases; null si la respuesta no es la esperada.
     */
    private fun latestTag(): String? {
        val c = java.net.URL("https://github.com/$REPO/releases/latest").openConnection() as java.net.HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.requestMethod = "HEAD"
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            c.setRequestProperty("User-Agent", Net.UA)
            if (c.responseCode !in 300..399) return null
            val loc = c.getHeaderField("Location") ?: return null
            Regex("/releases/tag/[vV]?([0-9][^/?#]*)").find(loc)?.let { return it.groupValues[1] }
            return if (loc.trimEnd('/').endsWith("/releases")) "" else null
        } finally {
            c.disconnect()
        }
    }

    private fun markChecked(ctx: Context) =
        ctx.getSharedPreferences(PREFS, 0).edit().putLong("update_checked", System.currentTimeMillis()).apply()

    /** Respaldo: la API de GitHub (trae tamaño y notas, pero tiene límite de consultas). */
    private fun checkViaApi(ctx: Context): Release? {
        val (json, _) = Net.getText(
            "https://api.github.com/repos/$REPO/releases/latest",
            mapOf("Accept" to "application/vnd.github+json")
        )
        val o = JSONObject(json)
        val version = o.optString("tag_name").trim().removePrefix("v").removePrefix("V")
        markChecked(ctx)
        if (compare(version, currentVersion(ctx)) <= 0) return null
        val assets = o.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk", true)) {
                return Release(version, o.optString("body").trim(), a.optString("browser_download_url"), a.optLong("size"))
            }
        }
        return null
    }

    /** Para el chequeo automático al abrir la app: como máximo cada 12 horas. */
    fun shouldAutoCheck(ctx: Context): Boolean =
        System.currentTimeMillis() - ctx.getSharedPreferences(PREFS, 0).getLong("update_checked", 0) > CHECK_EVERY_MS

    /** Para no insistir con un aviso que el usuario ya descartó. */
    fun wasDismissed(ctx: Context, version: String) =
        ctx.getSharedPreferences(PREFS, 0).getString("update_dismissed", null) == version

    fun dismiss(ctx: Context, version: String) =
        ctx.getSharedPreferences(PREFS, 0).edit().putString("update_dismissed", version).apply()

    /** Compara "1.2.10" con "1.2.9" número por número. */
    fun compare(a: String, b: String): Int {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val c = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (c != 0) return c
        }
        return 0
    }
}
