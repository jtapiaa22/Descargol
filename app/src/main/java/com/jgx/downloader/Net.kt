package com.jgx.downloader

import java.io.IOException
import java.io.InputStream
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/** HTTP mínimo sobre HttpURLConnection: sin librerías externas para que la app pese poco. */
object Net {
    const val UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    init {
        // Algunos hosts (Drive, Mediafire…) ponen cookies durante las redirecciones.
        if (CookieHandler.getDefault() == null) {
            CookieHandler.setDefault(CookieManager(null, CookiePolicy.ACCEPT_ALL))
        }
    }

    class Res(val conn: HttpURLConnection, val url: String) {
        val code: Int get() = conn.responseCode
        val type: String get() = conn.contentType?.lowercase() ?: ""
        val disposition: String? get() = conn.getHeaderField("Content-Disposition")
        val length: Long get() = conn.contentLengthLong
        fun isHtml(): Boolean {
            val d = disposition?.lowercase() ?: ""
            return (type.startsWith("text/html") || type.startsWith("application/xhtml")) &&
                !d.contains("attachment")
        }
        fun close() = try { conn.disconnect() } catch (_: Exception) {}
    }

    /**
     * Abre [url] siguiendo redirecciones manualmente (HttpURLConnection no salta de http a https
     * por su cuenta). Con [from] y [to] pide solo ese tramo (incluye el byte [to]).
     */
    fun open(url: String, headers: Map<String, String> = emptyMap(), from: Long = 0, to: Long = -1): Res {
        var current = url
        var hops = 0
        while (true) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", headers["User-Agent"] ?: UA)
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            c.setRequestProperty("Accept-Encoding", "identity")
            for ((k, v) in headers) if (k != "User-Agent" && v.isNotEmpty()) c.setRequestProperty(k, v)
            if (from > 0) c.setRequestProperty("Range", "bytes=$from-" + if (to >= 0) to.toString() else "")
            val code = c.responseCode
            if (code in 300..399 && code != 304) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("El servidor redirigió sin destino")
                current = URL(URL(current), loc.trim().replace(" ", "%20")).toString()
                if (++hops > 15) throw IOException("Demasiadas redirecciones")
                continue
            }
            if (code >= 400) {
                c.disconnect()
                throw HttpError(code)
            }
            return Res(c, current)
        }
    }

    fun readText(res: Res, max: Int = 1_500_000): String {
        val charset = Regex("charset=([\\w-]+)").find(res.type)?.groupValues?.get(1) ?: "UTF-8"
        res.conn.inputStream.use { input -> return String(readUpTo(input, max), charsetOr(charset)) }
    }

    fun getText(url: String, headers: Map<String, String> = emptyMap()): Pair<String, String> {
        val r = open(url, headers)
        try {
            return readText(r) to r.url
        } finally {
            r.close()
        }
    }

    private fun readUpTo(input: InputStream, max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < max) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun charsetOr(name: String) =
        try { charset(name) } catch (_: Exception) { Charsets.UTF_8 }

    /** Nombre de archivo a partir de Content-Disposition, la URL y el tipo MIME. */
    fun fileName(res: Res, hint: String? = null): String {
        var name: String? = null
        val cd = res.disposition ?: hint
        if (cd != null) {
            name = Regex("filename\\*\\s*=\\s*(?:UTF-8|utf-8)?''([^;]+)").find(cd)?.groupValues?.get(1)
                ?.let { dec(it) }
                ?: Regex("filename\\s*=\\s*\"?([^\";]+)\"?").find(cd)?.groupValues?.get(1)
        }
        if (name.isNullOrBlank()) {
            val path = res.url.substringBefore('?').substringBefore('#')
            name = dec(path.substringAfterLast('/'))
        }
        var n = sanitize(name ?: "")
        if (n.isBlank()) n = "descarga"
        val apkType = res.type.contains("android.package-archive")
        val ext = n.substringAfterLast('.', "").lowercase()
        if (apkType && ext != "apk") n = n.substringBeforeLast('.').ifBlank { "descarga" } + ".apk"
        else if (ext.isEmpty() || ext in listOf("php", "aspx", "asp", "jsp", "cgi")) {
            val guess = extFor(res.type)
            if (guess != null) n = (if (ext.isEmpty()) n else n.substringBeforeLast('.')) + "." + guess
        }
        return shorten(n, 120)
    }

    /** Recorta nombres muy largos sin perder la extensión (si no, un .apk dejaría de reconocerse como app). */
    fun shorten(n: String, max: Int): String {
        if (n.length <= max) return n
        val ext = n.substringAfterLast('.', "")
        if (ext.isEmpty() || ext.length > 10 || ext.length >= n.length - 1) return n.take(max)
        return n.substring(0, max - ext.length - 1).trimEnd('.', ' ', '_', '-') + "." + ext
    }

    private fun extFor(type: String): String? = when {
        type.contains("android.package-archive") -> "apk"
        type.contains("zip") -> "zip"
        type.contains("x-rar") -> "rar"
        type.contains("x-7z") -> "7z"
        type.contains("video/mp4") -> "mp4"
        type.contains("matroska") -> "mkv"
        type.contains("audio/mpeg") -> "mp3"
        type.contains("pdf") -> "pdf"
        type.startsWith("text/plain") -> "txt"
        type.contains("json") -> "json"
        type.contains("mpegurl") -> "m3u"
        else -> null
    }

    private fun dec(s: String) = try { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") } catch (_: Exception) { s }

    fun sanitize(s: String) = s.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.')

    class HttpError(val code: Int) : IOException(
        when (code) {
            404 -> "El archivo ya no existe (error 404)"
            403 -> "El servidor rechazó la descarga (error 403)"
            410 -> "El enlace expiró (error 410)"
            429 -> "Demasiadas solicitudes, probá en un rato (error 429)"
            in 500..599 -> "El servidor tiene problemas (error $code)"
            else -> "Error del servidor ($code)"
        }
    )
}
