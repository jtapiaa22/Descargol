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
            .filter { it.isFile && !isWorkFile(it.name) }
            .sortedByDescending { it.lastModified() }

    /** Archivos internos de las descargas a medias (no se muestran). */
    private fun isWorkFile(n: String) = n.endsWith(".part") || n.endsWith(".part.info") || n.endsWith(".info.tmp")

    /**
     * Limpieza al abrir la app (llamar fuera del hilo principal):
     * - descargas a medias que no se pueden continuar, o abandonadas hace más de una semana;
     * - APKs de Descargol ya instalados (los deja el actualizador).
     */
    fun cleanup(ctx: Context) {
        val now = System.currentTimeMillis()
        val hour = 60 * 60 * 1000L
        val files = dir(ctx).listFiles() ?: return
        for (f in files) {
            val n = f.name
            val age = now - f.lastModified()
            when {
                n.endsWith(".part") -> {
                    val info = Fetcher.Resume.stateFile(f)
                    // Sin estado no se puede continuar; una hora de margen por si hay una descarga en curso.
                    if (if (info.exists()) now - info.lastModified() > 7 * 24 * hour else age > hour) {
                        f.delete(); info.delete()
                    }
                }
                n.endsWith(".part.info") -> if (!File(f.path.removeSuffix(".info")).exists()) f.delete()
                n.endsWith(".info.tmp") -> if (age > hour) f.delete()
                n.startsWith("Descargol", true) && n.endsWith(".apk", true) -> {
                    val info = apkInfo(ctx, f)
                    val mine = installedVersion(ctx, ctx.packageName)
                    if (info != null && info.pkg == ctx.packageName && mine != null && info.versionCode <= mine) f.delete()
                }
            }
        }
    }

    /** true si [a] y [b] existen y tienen exactamente el mismo contenido. */
    fun sameContent(a: File, b: File): Boolean {
        if (!a.isFile || !b.isFile || a.length() != b.length()) return false
        return try {
            a.inputStream().buffered(64 * 1024).use { x ->
                b.inputStream().buffered(64 * 1024).use { y ->
                    val bx = ByteArray(64 * 1024)
                    val by = ByteArray(64 * 1024)
                    var n: Int
                    do {
                        n = readFully(x, bx)
                        if (n != readFully(y, by)) return false
                        for (i in 0 until n) if (bx[i] != by[i]) return false
                    } while (n > 0)
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n < 0) break
            total += n
        }
        return total
    }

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

    /** Lectura de APKs ya hecha, por archivo (se vuelve a leer si cambia el tamaño o la fecha). */
    private val apkCache = HashMap<String, Pair<String, ApkInfo?>>()

    private fun stamp(f: File) = "${f.length()}:${f.lastModified()}"

    /** Lo que ya está en memoria, sin leer el APK. null si nunca se leyó o el archivo cambió. */
    fun cachedApkInfo(file: File): Pair<Boolean, ApkInfo?> = synchronized(apkCache) {
        val c = apkCache[file.path]
        if (c != null && c.first == stamp(file)) true to c.second else false to null
    }

    /** Lee nombre, versión e ícono de un APK. Puede tardar: en listas, llamar fuera del hilo principal. */
    fun apkInfo(ctx: Context, file: File): ApkInfo? {
        cachedApkInfo(file).let { (known, info) -> if (known) return info }
        val info = readApkInfo(ctx, file)
        synchronized(apkCache) { apkCache[file.path] = stamp(file) to info }
        return info
    }

    private fun readApkInfo(ctx: Context, file: File): ApkInfo? = try {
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
