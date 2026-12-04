package com.jgx.downloader

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Resuelve el código/enlace, descarga con progreso y ofrece instalar. */
class DownloadActivity : Activity() {

    companion object {
        const val EXTRA_INPUT = "input"       // código o URL escrita por el usuario
        const val EXTRA_URL = "url"           // URL directa (desde el navegador)
        const val EXTRA_UA = "ua"
        const val EXTRA_COOKIE = "cookie"
        const val EXTRA_REFERER = "referer"
        const val EXTRA_CD = "cd"
        const val EXTRA_NO_HISTORY = "nohistory"
        const val EXTRA_FROM = "from"         // nombre del celular que mandó el código (envío por wifi)

        fun start(ctx: Context, input: String) =
            ctx.startActivity(Intent(ctx, DownloadActivity::class.java).putExtra(EXTRA_INPUT, input))
    }

    private class Cancelled : IOException()

    private lateinit var icon: ImageView
    private lateinit var iconBox: View
    private lateinit var loader: LoaderView
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var status: TextView
    private lateinit var percent: TextView
    private lateinit var details: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btn1: Button
    private lateinit var btn2: Button
    private lateinit var btn3: Button

    @Volatile private var cancelled = false
    @Volatile private var running = false
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var input: String? = null
    private var directUrl: String? = null
    private var lastUrl: String? = null
    private var result: File? = null
    private var apk: Store.ApkInfo? = null
    private var autoInstallDone = false
    private val headers = HashMap<String, String>()
    /** Antes de bajar se muestra qué es y de dónde viene; los enlaces del navegador o del actualizador ya vienen confirmados. */
    private var confirmed = false
    private var resumeUrl: String? = null
    private val installListener: (Boolean, String) -> Unit = { ok, msg -> onInstallResult(ok, msg) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_download)
        icon = findViewById(R.id.icon)
        iconBox = findViewById(R.id.iconBox)
        loader = findViewById(R.id.loader)
        title = findViewById(R.id.title)
        subtitle = findViewById(R.id.subtitle)
        status = findViewById(R.id.status)
        percent = findViewById(R.id.percent)
        details = findViewById(R.id.details)
        progress = findViewById(R.id.progress)
        btn1 = findViewById(R.id.btn1)
        btn2 = findViewById(R.id.btn2)
        btn3 = findViewById(R.id.btn3)
        Ui.zoomOnFocus(btn1, btn2, btn3)

        // En pantallas anchas (TV) la tarjeta no ocupa todo el ancho.
        val card = findViewById<View>(R.id.card)
        val widthDp = resources.configuration.screenWidthDp
        if (widthDp > 720) card.layoutParams = card.layoutParams.apply { width = Ui.dp(this@DownloadActivity, 640) }

        input = intent.getStringExtra(EXTRA_INPUT)
        directUrl = intent.getStringExtra(EXTRA_URL)
        intent.getStringExtra(EXTRA_UA)?.let { headers["User-Agent"] = it }
        intent.getStringExtra(EXTRA_COOKIE)?.let { headers["Cookie"] = it }
        intent.getStringExtra(EXTRA_REFERER)?.let { headers["Referer"] = it }
        confirmed = directUrl != null

        Installer.listener = installListener
        startWork()
    }

    override fun onResume() {
        super.onResume()
        Installer.resumePending(this)
        if (!running && result != null) showDone()
    }

    override fun onDestroy() {
        cancelled = true
        worker?.interrupt()
        releaseLocks()
        stopDots()
        if (Installer.listener === installListener) Installer.listener = null
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!running) {
            @Suppress("DEPRECATION")
            super.onBackPressed(); return
        }
        AlertDialog.Builder(this)
            .setTitle("¿Cancelar la descarga?")
            .setPositiveButton("Sí, cancelar") { _, _ -> cancelled = true; finish() }
            .setNegativeButton("Seguir descargando", null)
            .show()
    }

    // ------------------------------------------------------------------ trabajo

    private fun startWork() {
        cancelled = false
        running = true
        result = null
        apk = null
        startDots()
        subtitle.text = input?.let { if (Resolver.isCode(it)) "Código $it" else it } ?: hostOf(directUrl)
        status.setTextColor(getColor(R.color.text))
        showLoader()
        percent.text = ""
        details.text = ""
        progress.isIndeterminate = true
        progress.visibility = View.VISIBLE
        setButtons(Triple("Cancelar", { cancelled = true; worker?.interrupt(); finish() }, null))
        btn1.requestFocus()
        acquireLocks()
        worker = Thread({ work() }, "download").also { it.start() }
    }

    private fun work() {
        try {
            var url: String
            val inp = input
            val resume = resumeUrl
            resumeUrl = null
            if (resume != null) {
                url = resume // el usuario confirmó la vista previa: volvemos directo al archivo
            } else if (directUrl != null) {
                url = directUrl!!
            } else if (inp != null && Resolver.isCode(inp)) {
                ui { status.text = "Buscando el código $inp…" }
                url = Resolver.resolveCode(inp)
            } else {
                url = Resolver.normalizeUrl(inp ?: "") ?: throw IOException("La dirección no es válida")
            }
            checkCancel()
            lastUrl = url
            ui { subtitle.text = hostOf(url); status.text = "Analizando el enlace…" }
            if (resume == null) url = Resolver.rewrite(url)
            checkCancel()

            var htmlHops = 0
            while (true) {
                ui { status.text = "Conectando con ${hostOf(url)}…" }
                val res = Net.open(url, headers)
                checkCancel()
                lastUrl = res.url
                if (res.isHtml()) {
                    val html = try { Net.readText(res) } finally { res.close() }
                    val next = Resolver.findInHtml(html, res.url)
                    if (next != null && htmlHops++ < 4) {
                        url = Resolver.rewrite(next); continue
                    }
                    // Es una página web, no un archivo: dejamos que el usuario elija en el navegador.
                    ui { openInBrowser(res.url, auto = true) }
                    return
                }
                if (!confirmed) {
                    val name = Net.fileName(res, intent.getStringExtra(EXTRA_CD))
                    val total = res.length
                    val host = siteOf(res.url)
                    val fileUrl = url
                    res.close() // no dejamos la conexión colgada mientras el usuario decide
                    ui { showPreview(name, total, host, fileUrl) }
                    return
                }
                download(res, url)
                return
            }
        } catch (e: Exception) {
            if (!cancelled) ui { showError(describe(e)) }
        } finally {
            running = false
            ui { releaseLocks() }
        }
    }

    private fun download(first: Net.Res, sourceUrl: String) {
        val total = first.length
        val name = Net.fileName(first, intent.getStringExtra(EXTRA_CD))
        val dir = Store.dir(this)
        if (total > 0 && dir.usableSpace < total + 8L * 1024 * 1024) {
            first.close()
            throw IOException("No hay espacio suficiente: se necesitan ${Ui.size(total)} y quedan ${Ui.size(dir.usableSpace)}")
        }
        val target = unique(dir, name)
        val part = File(dir, target.name + ".part")
        part.delete()
        val ranges = first.conn.getHeaderField("Accept-Ranges")?.contains("bytes") == true

        ui {
            stopDots()
            title.text = target.name
            status.text = "Descargando…"
            progress.isIndeterminate = total <= 0
            progress.progress = 0
        }

        var res = first
        var done = 0L
        var attempts = 0
        val buf = ByteArray(64 * 1024)
        val start = SystemClock.elapsedRealtime()
        var lastUi = 0L
        var speedMark = start
        var speedBytes = 0L
        var speed = 0.0

        while (true) {
            try {
                if (cancelled) throw Cancelled()
                res.conn.inputStream.use { inp ->
                    FileOutputStream(part, done > 0).use { out ->
                        while (true) {
                            if (cancelled) throw Cancelled()
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            val now = SystemClock.elapsedRealtime()
                            if (now - speedMark >= 1000) {
                                val inst = (done - speedBytes) * 1000.0 / (now - speedMark)
                                speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
                                speedMark = now; speedBytes = done
                            }
                            if (now - lastUi >= 250) {
                                lastUi = now
                                val d = done; val s = speed
                                ui { showProgress(d, total, s) }
                            }
                        }
                    }
                }
                break
            } catch (e: IOException) {
                if (cancelled || e is Cancelled) {
                    res.close(); part.delete(); throw Cancelled()
                }
                if (total > 0 && done >= total) break
                if (++attempts > 4) throw e
                ui { status.text = "Conexión interrumpida, reintentando ($attempts/4)…" }
                res.close()
                try { Thread.sleep(1500L * attempts) } catch (_: InterruptedException) { part.delete(); throw Cancelled() }
                res = if (ranges && done > 0) {
                    val r = Net.open(sourceUrl, headers, from = done)
                    if (r.code != 206) done = 0
                    r
                } else {
                    done = 0
                    Net.open(sourceUrl, headers)
                }
                speedMark = SystemClock.elapsedRealtime(); speedBytes = done
                ui { status.text = "Descargando…" }
            }
        }
        res.close()
        if (total > 0 && done < total) throw IOException("La descarga quedó incompleta")
        if (!part.renameTo(target)) throw IOException("No se pudo guardar el archivo")

        if (!intent.getBooleanExtra(EXTRA_NO_HISTORY, false)) Store.remember(this, input ?: directUrl ?: sourceUrl, target.name)
        val info = if (target.name.endsWith(".apk", true)) Store.apkInfo(this, target) else null
        val secs = (SystemClock.elapsedRealtime() - start) / 1000
        ui {
            result = target
            apk = info
            details.text = "${Ui.size(target.length())} en ${Ui.duration(secs)}"
            showDone()
            // Como Downloader: al terminar un APK lanzamos el instalador automáticamente.
            if (info != null && !autoInstallDone) {
                val installed = Store.installedVersion(this, info.pkg)
                if (installed == null || installed < info.versionCode) {
                    autoInstallDone = true
                    Installer.install(this, target)
                }
            }
        }
    }

    // ------------------------------------------------------------------ UI

    private fun showProgress(done: Long, total: Long, speed: Double) {
        if (isFinishing) return
        if (total > 0) {
            progress.isIndeterminate = false
            progress.progress = (done * 1000 / total).toInt()
            percent.text = "${done * 100 / total}%"
        } else {
            percent.text = ""
        }
        val sb = StringBuilder(Ui.size(done))
        if (total > 0) sb.append(" de ").append(Ui.size(total))
        if (speed > 0) {
            sb.append("  ·  ").append(Ui.size(speed.toLong())).append("/s")
            if (total > 0) sb.append("  ·  quedan ").append(Ui.duration(((total - done) / speed).toLong()))
        }
        details.text = sb
    }

    /** Vista previa: nombre, sitio y tamaño, con Descargar / Cancelar. */
    private fun showPreview(name: String, total: Long, host: String, fileUrl: String) {
        if (isFinishing) return
        stopDots()
        progress.isIndeterminate = false
        progress.visibility = View.INVISIBLE
        percent.text = ""
        showIcon(getDrawable(R.drawable.ic_file), framed = true)
        title.text = name
        val inp = input
        subtitle.text = if (inp != null && Resolver.isCode(inp)) "Código $inp  ·  $host" else host
        status.setTextColor(getColor(R.color.text))
        val from = intent.getStringExtra(EXTRA_FROM)
        status.text = if (from != null) "Enviado desde $from. ¿Lo descargo?" else "¿Lo descargo?"
        val size = if (total > 0) Ui.size(total) else "Tamaño desconocido"
        val ext = name.substringAfterLast('.', "").lowercase()
        details.text = when {
            ext == "apk" -> "$size  ·  App para Android (APK)"
            ext.isNotEmpty() && ext != name.lowercase() -> "$size  ·  Archivo .$ext (no es una app)"
            else -> size
        }
        setButtons(Triple("Descargar", {
            confirmed = true
            resumeUrl = fileUrl
            startWork()
        }, null), Triple("Cancelar", { finish() }, null))
        btn1.requestFocus()
    }

    private fun showDone() {
        val f = result ?: return
        if (!f.exists()) { finish(); return }
        progress.isIndeterminate = false
        progress.progress = 1000
        percent.text = "100%"
        status.setTextColor(getColor(R.color.ok))
        val info = apk
        if (info != null) {
            title.text = info.label
            subtitle.text = "${f.name}  ·  v${info.version}  ·  ${Ui.size(f.length())}"
            if (info.icon != null) showIcon(info.icon, framed = false) else showIcon(getDrawable(R.drawable.ic_file), framed = true)
            val installed = Store.installedVersion(this, info.pkg)
            when {
                installed == null -> {
                    status.text = "Descarga completa ✓"
                    setButtons(Triple("Instalar", { Installer.install(this, f) }, null),
                        Triple("Eliminar", { deleteResult() }, null),
                        Triple("Mis archivos", { openFiles() }, null))
                }
                installed >= info.versionCode -> {
                    status.text = "Instalada ✓  (esta versión ya está en el equipo)"
                    setButtons(Triple("Abrir app", { Ui.launchApp(this, info.pkg) }, null),
                        Triple("Borrar APK", { deleteResult() }, null),
                        Triple("Reinstalar", { Installer.install(this, f) }, null))
                }
                else -> {
                    status.text = "Descarga completa ✓  (hay una versión anterior instalada)"
                    setButtons(Triple("Actualizar", { Installer.install(this, f) }, null),
                        Triple("Eliminar", { deleteResult() }, null),
                        Triple("Mis archivos", { openFiles() }, null))
                }
            }
        } else {
            showIcon(getDrawable(R.drawable.ic_file), framed = true)
            title.text = f.name
            status.text = "Descarga completa ✓"
            setButtons(Triple("Abrir", { Ui.openFile(this, f) }, null),
                Triple("Eliminar", { deleteResult() }, null),
                Triple("Mis archivos", { openFiles() }, null))
        }
        btn1.requestFocus()
    }

    private fun onInstallResult(ok: Boolean, msg: String) {
        if (isFinishing) return
        if (ok) showDone()
        else if (result != null) {
            status.setTextColor(getColor(R.color.error))
            status.text = msg
        }
    }

    private fun showError(msg: String) {
        if (isFinishing) return
        progress.isIndeterminate = false
        progress.progress = 0
        percent.text = ""
        stopDots()
        title.text = "No se pudo descargar"
        status.setTextColor(getColor(R.color.error))
        status.text = msg
        showIcon(getDrawable(R.drawable.ic_file), framed = true)
        val url = lastUrl
        if (url != null) {
            setButtons(Triple("Reintentar", { startWork() }, null),
                Triple("Abrir en navegador", { openInBrowser(url, auto = false) }, null))
        } else {
            setButtons(Triple("Reintentar", { startWork() }, null), Triple("Volver", { finish() }, null))
        }
        btn1.requestFocus()
    }

    private fun setButtons(vararg b: Triple<String, () -> Unit, Int?>) {
        val views = arrayOf(btn1, btn2, btn3)
        for ((i, v) in views.withIndex()) {
            val spec = b.getOrNull(i)
            if (spec == null) {
                v.visibility = View.GONE
            } else {
                v.visibility = View.VISIBLE
                v.text = spec.first
                v.setOnClickListener { spec.second() }
            }
        }
    }

    private fun deleteResult() {
        val f = result ?: return
        AlertDialog.Builder(this)
            .setTitle("¿Eliminar ${f.name}?")
            .setPositiveButton("Eliminar") { _, _ ->
                f.delete()
                Ui.toast(this, "Archivo eliminado")
                finish()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun openFiles() {
        startActivity(Intent(this, FilesActivity::class.java))
        finish()
    }

    private fun openInBrowser(url: String, auto: Boolean) {
        startActivity(Intent(this, BrowserActivity::class.java)
            .putExtra(BrowserActivity.EXTRA_URL, url)
            .putExtra(BrowserActivity.EXTRA_HINT, auto))
        finish()
    }

    // ------------------------------------------------------------------ animación

    private var dots = 0
    private val dotsTick = object : Runnable {
        override fun run() {
            dots = (dots + 1) % 4
            title.text = "Preparando" + ".".repeat(dots)
            title.postDelayed(this, 380)
        }
    }

    /** "Preparando", "Preparando.", "Preparando..", "Preparando..." mientras se resuelve el enlace. */
    private fun startDots() {
        title.removeCallbacks(dotsTick)
        dots = 0
        title.text = "Preparando"
        title.postDelayed(dotsTick, 380)
    }

    private fun stopDots() = title.removeCallbacks(dotsTick)

    private fun showLoader() {
        icon.visibility = View.GONE
        iconBox.background = null
        loader.visibility = View.VISIBLE
    }

    private fun showIcon(d: android.graphics.drawable.Drawable?, framed: Boolean) {
        loader.visibility = View.GONE
        icon.setImageDrawable(d)
        icon.visibility = View.VISIBLE
        val size = Ui.dp(this, if (framed) 38 else 68)
        icon.layoutParams = icon.layoutParams.apply { width = size; height = size }
        if (framed) iconBox.setBackgroundResource(R.drawable.bg_logo) else iconBox.background = null
    }

    // ------------------------------------------------------------------ util

    private fun ui(block: () -> Unit) = runOnUiThread { if (!isDestroyed) block() }

    private fun checkCancel() { if (cancelled) throw Cancelled() }

    /** "download2330.mediafire.com" → "mediafire.com" (para la vista previa). */
    private fun siteOf(url: String): String {
        val parts = hostOf(url).split('.')
        if (parts.size <= 2) return parts.joinToString(".")
        val keep = if (parts[parts.size - 2] in setOf("com", "net", "org", "gob", "gov", "co", "edu") && parts.last().length == 2) 3 else 2
        return parts.takeLast(keep).joinToString(".")
    }

    private fun hostOf(url: String?) = try { URL(url).host.removePrefix("www.") } catch (_: Exception) { url ?: "" }

    private fun unique(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
        var i = 1
        while (f.exists()) f = File(dir, "$base ($i)$ext").also { i++ }
        return f
    }

    private fun describe(e: Exception): String = when (e) {
        is Resolver.NotFound -> e.message ?: "Código inexistente"
        is Net.HttpError -> e.message ?: "Error del servidor"
        is UnknownHostException -> "Sin conexión a internet o el sitio no existe"
        is SocketTimeoutException -> "El servidor tardó demasiado en responder"
        is SSLException -> "Error de seguridad al conectar (revisá la fecha y hora del equipo)"
        is InterruptedIOException -> "Descarga interrumpida"
        else -> e.message ?: "Error inesperado (${e.javaClass.simpleName})"
    }

    private fun acquireLocks() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (wakeLock == null) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jgx:download").apply {
                setReferenceCounted(false)
                acquire(2 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseLocks() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }
}
