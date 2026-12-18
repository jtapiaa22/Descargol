package com.jgx.downloader

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Recibir archivos en la tele desde LocalSend (localsend.org): cualquier celular, iPhone o compu con LocalSend
 * ve a la tele en "Dispositivos cercanos" y le puede mandar archivos.
 *
 * Protocolo LocalSend v2 sin cifrar (HTTP), que LocalSend acepta aunque tenga el cifrado activado:
 * - Descubrimiento: anuncio por multicast UDP (224.0.0.167:53317) y se responde a los anuncios de los demás.
 * - HTTP en el puerto 53317: register/info (quién soy), prepare-upload (pide permiso: la tele pregunta),
 *   upload (cada archivo, llega "chunked") y cancel.
 * Nada se instala solo: al terminar se ofrece instalar o ver los archivos.
 * Si llega un texto que es un código o un link, se abre la vista previa como con "Enviar a la tele".
 */
class LocalSend(private val ctx: Context, private val listener: Listener) {

    interface Listener {
        /** Alguien quiere mandar archivos: contestar con answer(true/false). Hilo principal. */
        fun onOffer(offer: Offer, answer: (Boolean) -> Unit)
        fun onProgress(offer: Offer, done: Long)
        /** Terminó (bien, con error o sin respuesta). saved: lo que llegó completo. Hilo principal. */
        fun onFinished(offer: Offer, saved: List<File>, error: String?)
        fun onText(text: String, from: String)
    }

    class Item(val id: String, val name: String, val size: Long, val sha256: String?) {
        @Volatile var token = ""
        @Volatile var started = false
        @Volatile var file: File? = null
    }

    class Offer(val from: String, val items: List<Item>) {
        val total = items.sumOf { maxOf(0L, it.size) }
    }

    private class Session(val id: String, val ip: String, val offer: Offer) {
        @Volatile var accepted = false
        @Volatile var cancelled = false
        @Volatile var lastActivity = SystemClock.elapsedRealtime()
        @Volatile var received = 0L
        fun idle() = SystemClock.elapsedRealtime() - lastActivity
    }

    companion object {
        const val PORT = 53317
        private const val GROUP = "224.0.0.167"
        private const val API = "/api/localsend/v2/"
        private const val MAX_JSON = 2 shl 20
        /** Sin novedades del otro equipo en este tiempo, el envío se da por cortado. */
        private const val IDLE_MS = 60_000L
    }

    private val main = Handler(Looper.getMainLooper())
    private val fingerprint = UUID.randomUUID().toString().replace("-", "")
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: MulticastSocket? = null
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var session: Session? = null
    @Volatile private var stopWanted = false

    private fun info(): JSONObject = JSONObject()
        .put("alias", Remote.deviceName()).put("version", "2.1").put("deviceModel", "Descargol")
        .put("deviceType", "desktop").put("fingerprint", fingerprint).put("port", PORT)
        .put("protocol", "http").put("download", false)

    fun start() {
        stopWanted = false
        if (server != null) return
        val ss = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
        } catch (_: Exception) {
            return // puerto ocupado (por ejemplo, LocalSend instalado en la tele): no recibimos
        }
        server = ss
        Thread({ acceptLoop(ss) }, "ls-http").apply { isDaemon = true }.start()
        try {
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            // Sin este permiso muchos equipos descartan el multicast por wifi para ahorrar batería.
            lock = wifi.createMulticastLock("descargol").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }
        Thread({ multicast() }, "ls-udp").apply { isDaemon = true }.start()
    }

    /** Se apaga al salir de la pantalla; si hay un envío en curso, recién cuando termina (no se corta). */
    fun stop() {
        stopWanted = true
        if (session == null) shutdown()
    }

    /** Cancelado desde la tele. */
    fun cancel() {
        session?.let { it.cancelled = true; fail(it, null) }
    }

    private fun shutdown() {
        val ss = server
        server = null
        try { ss?.close() } catch (_: Exception) {}
        val u = udp
        udp = null
        try { u?.close() } catch (_: Exception) {}
        try { lock?.release() } catch (_: Exception) {}
        lock = null
    }

    // ------------------------------------------------------------------ descubrimiento

    private fun multicast() {
        val group = InetAddress.getByName(GROUP)
        val s = try {
            MulticastSocket(PORT).apply { @Suppress("DEPRECATION") joinGroup(group) }
        } catch (_: Exception) {
            return
        }
        if (server == null) { s.close(); return }
        udp = s
        fun announce(flag: Boolean) {
            try {
                val b = info().put("announce", flag).toString().toByteArray(Charsets.UTF_8)
                s.send(DatagramPacket(b, b.size, group, PORT))
            } catch (_: Exception) {
            }
        }
        Thread({
            for (d in longArrayOf(0, 500, 2000)) {
                Thread.sleep(d)
                if (udp !== s) break
                announce(true)
            }
        }, "ls-announce").apply { isDaemon = true }.start()
        val buf = ByteArray(8192)
        while (udp === s) {
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (_: Exception) { break }
            val o = try { JSONObject(String(p.data, 0, p.length, Charsets.UTF_8)) } catch (_: Exception) { continue }
            if (o.optString("fingerprint") == fingerprint) continue
            // Contestamos por UDP: el otro suele tener HTTPS con certificado propio y nos registra él solo.
            if (o.optBoolean("announce")) announce(false)
        }
        try { s.close() } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ HTTP

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (_: Exception) { break }
            Thread({ try { s.use { handle(it) } } catch (_: Exception) {} }, "ls-client").apply { isDaemon = true }.start()
        }
    }

    private fun handle(s: Socket) {
        s.soTimeout = 30_000 // los TV Box lentos pueden tardar en escribir
        val inp = BufferedInputStream(s.getInputStream())
        val first = line(inp) ?: return
        val target = first.split(' ').getOrNull(1) ?: return
        var len = -1L
        var chunked = false
        while (true) {
            val h = line(inp) ?: return
            if (h.isEmpty()) break
            val k = h.substringBefore(':').trim().lowercase()
            val v = h.substringAfter(':', "").trim()
            if (k == "content-length") len = v.toLongOrNull() ?: -1
            if (k == "transfer-encoding" && v.contains("chunked", true)) chunked = true
        }
        val body: InputStream = when {
            chunked -> Chunked(inp)
            else -> Limited(inp, maxOf(0L, len))
        }
        val query = target.substringAfter('?', "").split('&').filter { '=' in it }.associate {
            dec(it.substringBefore('=')) to dec(it.substringAfter('='))
        }
        val ip = s.inetAddress?.hostAddress ?: ""
        val (status, json) = when (target.substringBefore('?')) {
            API + "register", API + "info" -> "200 OK" to info()
            API + "prepare-upload" -> prepare(readJson(body), ip)
            API + "upload" -> upload(query, body, ip)
            API + "cancel" -> {
                session?.takeIf { it.id == query["sessionId"] && it.ip == ip }?.let { it.cancelled = true; fail(it, "Se canceló desde ${it.offer.from}") }
                "200 OK" to null
            }
            else -> "404 Not Found" to null
        }
        val b = json?.toString()?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val out = s.getOutputStream()
        out.write(("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray())
        out.write(b)
        out.flush()
    }

    private fun prepare(o: JSONObject?, ip: String): Pair<String, JSONObject?> {
        val files = o?.optJSONObject("files") ?: return "400 Bad Request" to null
        val from = o.optJSONObject("info")?.optString("alias")?.replace(Regex("\\p{Cntrl}"), "")?.trim()?.take(40)
            .let { if (it.isNullOrEmpty()) "otro equipo" else it }
        val items = ArrayList<Item>()
        var text: String? = null
        for (k in files.keys()) {
            val f = files.optJSONObject(k) ?: continue
            items += Item(k, safeName(f.optString("fileName")), f.optLong("size", -1),
                f.optString("sha256").lowercase().takeIf { it.length == 64 })
            if (f.optString("fileType").startsWith("text/") && !f.isNull("preview")) text = f.optString("preview")
        }
        if (items.isEmpty()) return "400 Bad Request" to null
        // Un mensaje de texto viene entero en "preview": no hace falta transferir nada (204).
        if (items.size == 1 && text != null) {
            val t = text.take(4096)
            main.post { listener.onText(t, from) }
            return "204 No Content" to null
        }
        val offer = Offer(from, items)
        val ses = Session(UUID.randomUUID().toString(), ip, offer)
        synchronized(this) {
            val cur = session
            if (cur != null && cur.idle() < IDLE_MS) return "409 Conflict" to null
            session = ses
        }
        if (offer.total > Store.dir(ctx).usableSpace - 20L * 1024 * 1024) {
            fail(ses, "No hay espacio para recibir ${Ui.size(offer.total)} de $from. Liberá espacio en Mis archivos.")
            return "403 Forbidden" to null
        }
        // La tele pregunta; la respuesta HTTP espera hasta que el usuario conteste (como hace LocalSend).
        val latch = CountDownLatch(1)
        var ok = false
        main.post { listener.onOffer(offer) { a -> ok = a; latch.countDown() } }
        if (!latch.await(IDLE_MS, TimeUnit.MILLISECONDS) || !ok || ses.cancelled) {
            fail(ses, null)
            return "403 Forbidden" to null
        }
        items.forEach { it.token = UUID.randomUUID().toString() }
        ses.accepted = true
        ses.lastActivity = SystemClock.elapsedRealtime()
        watchdog(ses)
        return "200 OK" to JSONObject().put("sessionId", ses.id)
            .put("files", JSONObject().apply { items.forEach { put(it.id, it.token) } })
    }

    private fun upload(q: Map<String, String>, body: InputStream, ip: String): Pair<String, JSONObject?> {
        val ses = session ?: return "403 Forbidden" to null
        if (!ses.accepted || q["sessionId"] != ses.id || ip != ses.ip) return "403 Forbidden" to null
        val item = ses.offer.items.firstOrNull { it.id == q["fileId"] } ?: return "403 Forbidden" to null
        val dir = Store.dir(ctx)
        val target: File
        synchronized(this) {
            if (item.token.isEmpty() || item.token != q["token"] || item.started) return "403 Forbidden" to null
            item.started = true
            target = Store.unique(dir, item.name)
            File(dir, target.name + ".part").createNewFile() // reserva el nombre
        }
        val part = File(dir, target.name + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        var n = 0L
        var lastPost = 0L
        try {
            FileOutputStream(part).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val k = body.read(buf)
                    if (k < 0) break
                    if (ses.cancelled) throw IOException("cancelado")
                    out.write(buf, 0, k)
                    md.update(buf, 0, k)
                    n += k
                    synchronized(ses) { ses.received += k }
                    val now = SystemClock.elapsedRealtime()
                    ses.lastActivity = now
                    if (now - lastPost > 300) {
                        lastPost = now
                        val done = ses.received
                        main.post { listener.onProgress(ses.offer, done) }
                    }
                }
            }
        } catch (_: Exception) {
            part.delete()
            fail(ses, if (ses.cancelled) null else "Se cortó el envío desde ${ses.offer.from}")
            return "500 Internal Server Error" to null
        }
        val hash = md.digest().joinToString("") { "%02x".format(it) }
        if (item.sha256 != null && hash != item.sha256) {
            part.delete()
            fail(ses, "${item.name} llegó dañado. Probá mandarlo de nuevo.")
            return "422 Unprocessable Entity" to null
        }
        if (item.size >= 0 && n != item.size) {
            part.delete()
            fail(ses, "${item.name} llegó incompleto. Probá mandarlo de nuevo.")
            return "400 Bad Request" to null
        }
        // Si ya estaba el mismo archivo (aunque con otro nombre), no guardamos otra copia.
        val same = Store.files(ctx).firstOrNull { it.length() == n && Store.sameContent(it, part) }
        if (same != null) {
            part.delete()
            same.setLastModified(System.currentTimeMillis())
            item.file = same
        } else if (part.renameTo(target)) {
            item.file = target
        } else {
            part.delete()
            fail(ses, "No se pudo guardar ${item.name}.")
            return "500 Internal Server Error" to null
        }
        if (ses.offer.items.all { it.file != null }) end(ses, null)
        return "200 OK" to null
    }

    /** Si el otro equipo deja de mandar sin avisar, no dejamos la tele esperando para siempre. */
    private fun watchdog(ses: Session) {
        Thread({
            while (session === ses) {
                Thread.sleep(5000)
                if (session === ses && ses.idle() > IDLE_MS) fail(ses, "${ses.offer.from} dejó de mandar.")
            }
        }, "ls-watchdog").apply { isDaemon = true }.start()
    }

    private fun fail(ses: Session, error: String?) = end(ses, error)

    private fun end(ses: Session, error: String?) {
        synchronized(this) {
            if (session !== ses) return
            session = null
        }
        val saved = ses.offer.items.mapNotNull { it.file }
        main.post {
            listener.onFinished(ses.offer, saved, error)
            if (stopWanted && session == null) shutdown()
        }
    }

    // ------------------------------------------------------------------ utilidades

    /** Solo el nombre (nunca carpetas: "../" vendría de la red), sin caracteres raros y con largo razonable. */
    private fun safeName(n: String): String {
        val base = n.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\p{Cntrl}:*?\"<>|]"), "_").trim().trim('.')
        return Net.shorten(base.ifEmpty { "archivo" }, 120)
    }

    private fun dec(s: String) = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun readJson(inp: InputStream): JSONObject? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val k = inp.read(buf)
            if (k < 0) break
            out.write(buf, 0, k)
            if (out.size() > MAX_JSON) return null
        }
        return try { JSONObject(out.toString("UTF-8")) } catch (_: Exception) { null }
    }

    private fun line(inp: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (b.size() < 8192) {
            val c = inp.read()
            if (c < 0) return if (b.size() == 0) null else b.toString("UTF-8")
            if (c == '\n'.code) return b.toString("UTF-8").trimEnd('\r')
            b.write(c)
        }
        return null
    }

    /** Cuerpo con Content-Length: no lee de más. */
    private class Limited(private val inp: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = if (left <= 0) -1 else inp.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val k = inp.read(b, off, minOf(len.toLong(), left).toInt())
            if (k > 0) left -= k
            return k
        }
    }

    /** Cuerpo "Transfer-Encoding: chunked" (así manda LocalSend los archivos). */
    private inner class Chunked(private val inp: InputStream) : InputStream() {
        private var left = 0L
        private var done = false

        private fun next(): Boolean {
            if (done) return false
            if (left > 0) return true
            val size = (line(inp) ?: throw IOException("chunked")).substringBefore(';').trim().toLongOrNull(16)
                ?: throw IOException("chunked")
            if (size == 0L) {
                while (!line(inp).isNullOrEmpty()) { } // trailers
                done = true
                return false
            }
            left = size
            return true
        }

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!next()) return -1
            val k = inp.read(b, off, minOf(len.toLong(), left).toInt())
            if (k < 0) throw IOException("chunked")
            left -= k
            if (left == 0L) line(inp) // el \r\n que cierra cada parte
            return k
        }
    }
}
