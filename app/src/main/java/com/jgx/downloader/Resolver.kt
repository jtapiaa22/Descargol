package com.jgx.downloader

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL

/** Convierte lo que escribe el usuario (código o URL) en un enlace descargable. */
object Resolver {

    class NotFound(msg: String) : IOException(msg)

    fun isCode(s: String) = s.trim().matches(Regex("\\d{1,12}"))

    /** "go.aftvnews.com/12345" o "aftv.news/12345" → "12345"; null si no es un enlace del acortador. */
    fun codeFromUrl(s: String): String? =
        Regex("^(?:https?://)?(?:[\\w-]+\\.)*(?:aftvnews\\.com|aftv\\.news)/(\\d{1,12})/?(?:[?#].*)?$", RegexOption.IGNORE_CASE)
            .find(s.trim())?.groupValues?.get(1)

    /** Normaliza una URL escrita a mano ("ejemplo.com/x" → "http://ejemplo.com/x"). */
    fun normalizeUrl(input: String): String? {
        val s = input.trim()
        if (s.isEmpty()) return null
        val withScheme = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(s)) s else "http://$s"
        return try {
            val u = URL(withScheme)
            if (u.protocol != "http" && u.protocol != "https") null
            else if (u.host.isNullOrEmpty() || !u.host.contains('.') && u.host != "localhost") null
            else withScheme
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Direcciones del acortador de AFTVnews, en orden. La actual es go.aftvnews.com (HTTPS);
     * aftv.news queda de respaldo porque dejó de responder en algunas redes.
     */
    private val CODE_HOSTS = listOf("https://go.aftvnews.com/", "http://aftv.news/")

    /** Resuelve un código de AFTVnews leyendo la página intermedia de redirección. */
    fun resolveCode(code: String): String {
        var last: Exception? = null
        for (base in CODE_HOSTS) {
            try {
                return resolveCodeAt(base, code.trim())
            } catch (e: NotFound) {
                throw e
            } catch (e: Net.HttpError) {
                if (e.code == 404) throw NotFound("El código ${code.trim()} no existe")
                last = e
            } catch (e: IOException) {
                last = e // sin conexión con este host: probamos el siguiente
            }
        }
        throw last ?: IOException("No se pudo buscar el código")
    }

    private fun resolveCodeAt(base: String, code: String): String {
        val (html, finalUrl) = Net.getText(base + code)
        val host = try { URL(finalUrl).host.lowercase() } catch (_: Exception) { "" }
        // Si el acortador ya nos llevó fuera de AFTVnews, ese es el destino.
        if (host.isNotEmpty() && !host.endsWith("aftv.news") && !host.endsWith("aftvnews.com")) return finalUrl

        val title = Regex("<title>([^<]*)</title>", RegexOption.IGNORE_CASE).find(html)?.groupValues?.get(1) ?: ""
        if (title.trim().startsWith("Search", ignoreCase = true) ||
            html.contains("that you entered does not exist", ignoreCase = true)) {
            throw NotFound("El código ${code.trim()} no existe o fue eliminado")
        }
        val target =
            Regex("id=\"redirect_noscript\"[\\s\\S]*?href=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
                ?: Regex("id=\"redirect_message\"[\\s\\S]*?href=\"([^\"]+)\"").find(html)?.groupValues?.get(1)
                ?: Regex("window\\.location(?:\\.href)?\\s*=\\s*([\"'])(https?://.+?)\\1").find(html)?.groupValues?.get(2)
                ?: throw IOException("No se pudo leer el destino del código (la página de AFTVnews pudo cambiar)")
        return htmlDecode(target).trim()
    }

    /** Reescribe enlaces conocidos (Drive, Dropbox, GitHub, OneDrive) a su versión de descarga directa. */
    fun rewrite(url: String): String {
        val u = try { URL(url) } catch (_: Exception) { return url }
        val host = u.host.lowercase().removePrefix("www.")
        val path = u.path ?: ""

        if (host == "drive.google.com" || host == "docs.google.com") {
            val id = Regex("/d/([\\w-]{10,})").find(path)?.groupValues?.get(1)
                ?: Regex("[?&]id=([\\w-]{10,})").find(url)?.groupValues?.get(1)
            if (id != null && !path.contains("/folders/")) {
                return "https://drive.usercontent.google.com/download?id=$id&export=download&confirm=t"
            }
        }
        if (host.endsWith("dropbox.com")) {
            return when {
                Regex("[?&]dl=0").containsMatchIn(url) -> url.replace(Regex("([?&])dl=0"), "$1dl=1")
                !Regex("[?&](dl|raw)=1").containsMatchIn(url) -> url + (if (u.query == null) "?" else "&") + "dl=1"
                else -> url
            }
        }
        if (host == "github.com") {
            Regex("^/([^/]+)/([^/]+)/blob/(.+)$").find(path)?.let {
                return "https://github.com/${it.groupValues[1]}/${it.groupValues[2]}/raw/${it.groupValues[3]}"
            }
            Regex("^/([^/]+)/([^/]+?)(?:\\.git)?/?(?:/releases(?:/latest|/tag/([^/]+))?)?/?$").find(path)?.let {
                if (path.contains("/releases") || path.count { c -> c == '/' } <= 2) {
                    githubReleaseApk(it.groupValues[1], it.groupValues[2], it.groupValues[3].ifEmpty { null })
                        ?.let { apk -> return apk }
                }
            }
        }
        if (host == "1drv.ms" || host.endsWith("onedrive.live.com")) {
            if (!url.contains("download")) {
                val enc = android.util.Base64.encodeToString(url.toByteArray(), android.util.Base64.NO_WRAP)
                    .trimEnd('=').replace('/', '_').replace('+', '-')
                return "https://api.onedrive.com/v1.0/shares/u!$enc/root/content"
            }
        }
        return url
    }

    private fun githubReleaseApk(owner: String, repo: String, tag: String?): String? = try {
        val api = if (tag == null) "https://api.github.com/repos/$owner/$repo/releases/latest"
        else "https://api.github.com/repos/$owner/$repo/releases/tags/$tag"
        val (json, _) = Net.getText(api, mapOf("Accept" to "application/vnd.github+json"))
        val assets: JSONArray = JSONObject(json).optJSONArray("assets") ?: JSONArray()
        val apks = (0 until assets.length()).map { assets.getJSONObject(it) }
            .map { it.optString("name") to it.optString("browser_download_url") }
            .filter { it.first.endsWith(".apk", true) }
        pickApk(apks, android.os.Build.SUPPORTED_ABIS?.toList() ?: emptyList())
    } catch (_: Exception) {
        null
    }

    /** Arquitecturas y cómo suelen aparecer en el nombre del APK. Las de 64 bits van antes (x86 está dentro de x86_64). */
    private val ABI_NAMES = listOf(
        "arm64-v8a" to listOf("arm64-v8a", "arm64", "aarch64", "armv8"),
        "armeabi-v7a" to listOf("armeabi-v7a", "armeabi", "armv7", "arm32"),
        "x86_64" to listOf("x86_64", "x86-64", "x64"),
        "x86" to listOf("x86")
    )

    /**
     * Elige entre los APK de una release ([name] to [url]) el que sirve en este equipo ([abis]: de la más preferida
     * a la menos, como Build.SUPPORTED_ABIS). Primero el de la arquitectura principal, después uno universal
     * (sin arquitectura en el nombre), después el de otra arquitectura compatible. Nunca uno incompatible si hay otro.
     */
    fun pickApk(apks: List<Pair<String, String>>, abis: List<String>): String? {
        fun score(name: String): Int {
            val n = name.lowercase()
            val abi = ABI_NAMES.firstOrNull { (_, aliases) -> aliases.any { n.contains(it) } }?.first
                ?: return 85 // universal o sin arquitectura
            val i = abis.indexOf(abi)
            return when {
                abis.isEmpty() -> 50
                i == 0 -> 100
                i > 0 -> 80 - i
                else -> 0 // no corre en este equipo
            }
        }
        return apks.maxByOrNull { score(it.first) }?.second
    }

    /**
     * Cuando la descarga devuelve una página HTML, intenta encontrar el archivo real dentro
     * (Mediafire, meta refresh, redirección por JavaScript o enlaces a .apk).
     */
    fun findInHtml(html: String, base: String): String? {
        Regex("https?://download\\d*\\.mediafire\\.com/[^\"'\\s<>]+").find(html)?.let { return htmlDecode(it.value) }
        mediafireButton(html, base)?.let { return it }
        Regex("<meta[^>]+http-equiv\\s*=\\s*[\"']?refresh[\"']?[^>]*content\\s*=\\s*[\"']\\s*\\d+\\s*;\\s*url\\s*=\\s*([^\"'>]+)",
            RegexOption.IGNORE_CASE).find(html)?.let { return abs(base, htmlDecode(it.groupValues[1].trim())) }
        Regex("window\\.location(?:\\.href)?\\s*=\\s*([\"'])(https?://.+?)\\1").find(html)?.let {
            return htmlDecode(it.groupValues[2])
        }
        val apks = Regex("href\\s*=\\s*[\"']([^\"']+\\.apk(?:\\?[^\"']*)?)[\"']", RegexOption.IGNORE_CASE)
            .findAll(html).map { abs(base, htmlDecode(it.groupValues[1])) }.distinct().toList()
        if (apks.size == 1) return apks[0]
        return null
    }

    /**
     * Mediafire ya no pone el enlace directo en la primera página: el botón "downloadButton" lleva a la
     * misma página con un parámetro dkey, y recién esa trae download*.mediafire.com. A veces el enlace
     * viene en base64 en data-scrambled-url.
     */
    private fun mediafireButton(html: String, base: String): String? {
        if (!base.contains("mediafire.com")) return null
        // Los atributos pueden traer ">" adentro (onclick="() => ..."), así que se respetan las comillas.
        val tag = Regex("<a\\b(?:[^>\"']|\"[^\"]*\"|'[^']*')*?\\bid=\"downloadButton\"(?:[^>\"']|\"[^\"]*\"|'[^']*')*>")
            .find(html)?.value ?: return null
        Regex("data-scrambled-url=\"([^\"]+)\"").find(tag)?.let {
            try {
                val decoded = String(android.util.Base64.decode(it.groupValues[1], android.util.Base64.DEFAULT))
                if (decoded.startsWith("http")) return decoded
            } catch (_: Exception) {
            }
        }
        val href = Regex("\\bhref=\"([^\"]+)\"").find(tag)?.groupValues?.get(1) ?: return null
        val url = abs(base, htmlDecode(href))
        return if (url.startsWith("http") && url != base) url else null
    }

    private fun abs(base: String, href: String) = try { URL(URL(base), href).toString() } catch (_: Exception) { href }

    fun htmlDecode(s: String): String = s
        .replace("&amp;", "&").replace("&#038;", "&").replace("&#38;", "&")
        .replace("&quot;", "\"").replace("&#039;", "'").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")
}
