package com.jgx.downloader

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Historial y carpeta de descargas. */
object Store {
    private const val PREFS = "jgx"
    private const val MAX_HISTORY = 15

    class Entry(val input: String, val name: String, val time: Long)

    fun dir(ctx: Context): File {
        val d = ctx.getExternalFilesDir("Descargas") ?: File(ctx.filesDir, "Descargas")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun files(ctx: Context): List<File> =
        (dir(ctx).listFiles() ?: emptyArray())
            .filter { it.isFile && !it.name.endsWith(".part") }
            .sortedByDescending { it.lastModified() }

    fun history(ctx: Context): List<Entry> {
        val raw = ctx.getSharedPreferences(PREFS, 0).getString("history", "[]")
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Entry(o.optString("i"), o.optString("n"), o.optLong("t"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun remember(ctx: Context, input: String, name: String) {
        val list = history(ctx).filter { it.input != input }.toMutableList()
        list.add(0, Entry(input, name, System.currentTimeMillis()))
        save(ctx, list.take(MAX_HISTORY))
    }

    fun forget(ctx: Context, input: String) = save(ctx, history(ctx).filter { it.input != input })

    fun clearHistory(ctx: Context) = save(ctx, emptyList())

    private fun save(ctx: Context, list: List<Entry>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("i", it.input).put("n", it.name).put("t", it.time)) }
        ctx.getSharedPreferences(PREFS, 0).edit().putString("history", arr.toString()).apply()
    }

    /** Datos de un APK descargado (nombre, versión, ícono) sin instalarlo. */
    class ApkInfo(val label: String, val pkg: String, val version: String, val versionCode: Long, val icon: Drawable?)

    fun apkInfo(ctx: Context, file: File): ApkInfo? = try {
        val pm = ctx.packageManager
        val pi: PackageInfo? = pm.getPackageArchiveInfo(file.absolutePath, 0)
        pi?.applicationInfo?.let { ai ->
            ai.sourceDir = file.absolutePath
            ai.publicSourceDir = file.absolutePath
            @Suppress("DEPRECATION")
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            ApkInfo(
                pm.getApplicationLabel(ai).toString(), pi.packageName, pi.versionName ?: "",
                code, try { pm.getApplicationIcon(ai) } catch (_: Exception) { null }
            )
        }
    } catch (_: Exception) {
        null
    }

    fun installedVersion(ctx: Context, pkg: String): Long? = try {
        val pi = ctx.packageManager.getPackageInfo(pkg, 0)
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
