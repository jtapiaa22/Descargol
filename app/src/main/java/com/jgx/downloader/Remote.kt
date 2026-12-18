package com.jgx.downloader

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/**
 * Enviar un código o enlace del celular a la tele por la red wifi de la casa, sin servidores.
 *
 * La tele (con Descargol abierto) escucha en un puerto TCP fijo y se anuncia por NSD/mDNS.
 * El celular la encuentra (o se escribe la IP a mano) y manda una línea JSON:
 *   {"v":1,"from":"Galaxy S9","input":"7696086"}  →  responde {"ok":true}
 * Lo recibido nunca se descarga solo: abre la vista previa y el usuario confirma en la tele.
 *
 * En el mismo puerto también contesta a un navegador (http://IP:47811): una página para pegar el código o el
 * link, así se puede mandar desde un iPhone, una compu o un celular sin Descargol. La tele muestra un QR con
 * esa dirección. Se distingue por la primera línea: el envío de Descargol empieza con "{", el navegador con
 * "GET " o "POST ".
 */
object Remote {
    const val PORT = 47811
    private const val TYPE = "_descargol._tcp."
    private const val MAX_LINE = 4096

    fun deviceName(): String {
        val m = Build.MODEL ?: "Android"
        val b = Build.MANUFACTURER ?: ""
        return (if (m.startsWith(b, true)) m else "$b $m").trim().take(40)
    }

    /** IPv4 de la red local (wifi o cable) para mostrarla en la tele; null si no hay red. */
    fun localIp(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress }?.hostAddress
    } catch (_: Exception) {
        null
    }

    /** Acepta solo códigos o direcciones http(s) válidas. */
    fun clean(input: String?): String? {
        val s = input?.trim()?.take(2048) ?: return null
        if (s.isEmpty()) return null
        if (Resolver.isCode(s)) return s
        val u = Resolver.normalizeUrl(s) ?: return null
        return if (u.startsWith("http://") || u.startsWith("https://")) u else null
    }

    // ------------------------------------------------------------------ tele: recibir

    class Receiver(private val ctx: Context, private val onReceive: (input: String, from: String) -> Unit) {
        private val main = Handler(Looper.getMainLooper())
        @Volatile private var server: ServerSocket? = null
        private var nsd: NsdManager? = null
        private var registered: NsdManager.RegistrationListener? = null

        fun start() {
            if (server != null) return
            val ss = try {
                ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
            } catch (_: Exception) {
                return // puerto ocupado u otra falla: simplemente no recibimos
            }
            server = ss
            Thread({ acceptLoop(ss) }, "remote-rx").apply { isDaemon = true }.start()
            register()
        }

        fun stop() {
            val ss = server
            server = null
            try { ss?.close() } catch (_: Exception) {}
            val l = registered
            registered = null
            if (l != null) try { nsd?.unregisterService(l) } catch (_: Exception) {}
        }

        private fun acceptLoop(ss: ServerSocket) {
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                Thread({ handle(s) }, "remote-client").apply { isDaemon = true }.start()
            }
        }

        private fun handle(s: Socket) {
            try {
                s.use {
                    it.soTimeout = 5000
                    val r = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.UTF_8))
                    val line = readLine(r)
                    if (line != null && (line.startsWith("GET ") || line.startsWith("POST "))) {
                        web(it, r, line.trimEnd('\r'))
                        return
                    }
                    val o = try { JSONObject(line ?: "") } catch (_: Exception) { null }
                    val input = clean(o?.optString("input"))
                    val from = o?.optString("from")?.replace(Regex("[\\p{Cntrl}]"), "")?.trim()?.take(40)
                        .let { f -> if (f.isNullOrEmpty()) "otro equipo" else f }
                    val out = it.getOutputStream()
                    if (input == null) {
                        out.write("{\"ok\":false}\n".toByteArray()); return
                    }
                    out.write(("{\"ok\":true,\"name\":" + JSONObject.quote(deviceName()) + "}\n").toByteArray())
                    out.flush()
                    main.post { if (server != null) onReceive(input, from) }
                }
            } catch (_: Exception) {
            }
        }

        // -------------------------------------------------------------- página web para cualquier celular

        private fun web(s: Socket, r: BufferedReader, first: String) {
            val method = first.substringBefore(' ')
            val path = first.substringAfter(' ').substringBefore(' ')
            var len = 0
            var agent = ""
            while (true) {
                val h = readLine(r)?.trimEnd('\r') ?: return
                if (h.isEmpty()) break
                val k = h.substringBefore(':').trim().lowercase()
                val v = h.substringAfter(':', "").trim()
                if (k == "content-length") len = v.toIntOrNull() ?: -1
                if (k == "user-agent") agent = v
            }
            val out = s.getOutputStream()
            if (method == "POST") {
                if (len !in 0..MAX_LINE) return reply(out, "413 Payload Too Large", "")
                // El formulario llega como "t=..." (urlencoded: solo caracteres ASCII, así que bytes = caracteres).
                val buf = CharArray(len)
                var n = 0
                while (n < len) { val k = r.read(buf, n, len - n); if (k < 0) break; n += k }
                val t = String(buf, 0, n).split('&').firstOrNull { it.startsWith("t=") }?.substring(2)
                val input = clean(t?.let { try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } })
                // La respuesta va en el mismo envío (sin redirigir): al recibir, la tele abre la vista previa y deja
                // de escuchar, así que un segundo pedido del navegador ya no tendría quién lo atienda.
                reply(out, "200 OK", page(if (input != null) "ok" else "mal"))
                if (input != null) main.post { if (server != null) onReceive(input, browser(agent)) }
                return
            }
            if (path.substringBefore('?') != "/") return reply(out, "404 Not Found", "")
            reply(out, "200 OK", page(""))
        }

        private fun reply(out: java.io.OutputStream, status: String, body: String) {
            val b = body.toByteArray(Charsets.UTF_8)
            out.write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(b)
            out.flush()
        }

        private fun browser(agent: String) = when {
            "iPhone" in agent -> "un iPhone"
            "iPad" in agent -> "un iPad"
            "Android" in agent -> "un celular Android"
            else -> "un navegador"
        }

        private fun page(result: String): String {
            val tv = deviceName().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            val msg = when (result) {
                "ok" -> "<p class=ok>¡Listo! Mirá la tele y confirmá ahí la descarga. Para mandar otro, la tele tiene que " +
                    "estar en la pantalla principal de Descargol.</p>"
                "mal" -> "<p class=err>Eso no parece un código ni un link. Probá de nuevo.</p>"
                else -> ""
            }
            return "<!doctype html><html lang=es><meta charset=utf-8>" +
                "<meta name=viewport content=\"width=device-width,initial-scale=1\"><title>Descargol</title><style>" +
                "body{font:17px system-ui,sans-serif;background:#0a0f1e;color:#e8ecf6;margin:0;padding:28px 20px}" +
                "main{max-width:420px;margin:auto}h1{font-size:23px;margin:0 0 6px}p{color:#9aa4bd;margin:0}" +
                "input,button{box-sizing:border-box;width:100%;font:inherit;font-size:18px;padding:15px;border-radius:14px;margin-top:18px}" +
                "input{background:#141c36;color:#fff;border:1px solid #2c3a66}" +
                "button{background:#2f6bff;color:#fff;border:0;font-weight:600}.ok{color:#4ade80;margin-top:18px}.err{color:#f87171;margin-top:18px}" +
                "</style><main><h1>Enviar a la tele</h1><p>$tv · Descargol</p>$msg" +
                "<form method=post action=/><input name=t placeholder=\"Código o link\" autocomplete=off autocapitalize=off " +
                "autocorrect=off spellcheck=false required><button>Enviar a la tele</button></form>" +
                "<p style=\"margin-top:22px;font-size:14px\">Después confirmás la descarga en la tele.</p></main></html>"
        }

        private fun readLine(r: BufferedReader): String? {
            val sb = StringBuilder()
            while (sb.length < MAX_LINE) {
                val c = r.read()
                if (c < 0 || c == '\n'.code) break
                sb.append(c.toChar())
            }
            return if (sb.length >= MAX_LINE) null else sb.toString()
        }

        private fun register() {
            try {
                val m = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
                nsd = m
                val info = NsdServiceInfo().apply {
                    serviceName = "Descargol · ${deviceName()}"
                    serviceType = TYPE
                    port = PORT
                }
                val l = object : NsdManager.RegistrationListener {
                    override fun onServiceRegistered(i: NsdServiceInfo) {}
                    override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { if (registered === this) registered = null }
                    override fun onServiceUnregistered(i: NsdServiceInfo) {}
                    override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
                }
                registered = l
                m.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            } catch (_: Exception) {
                registered = null
            }
        }
    }

    // ------------------------------------------------------------------ celular: buscar y mandar

    class Tv(val name: String, val host: String, val port: Int)

    /** Busca teles con Descargol abierto. Resuelve de a una (en Android viejo NSD no permite más). */
    class Finder(ctx: Context, private val onChange: (List<Tv>) -> Unit) {
        private val main = Handler(Looper.getMainLooper())
        private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
        private val found = LinkedHashMap<String, Tv>()
        private val queue = ArrayDeque<NsdServiceInfo>()
        private var resolving = false
        private var listener: NsdManager.DiscoveryListener? = null

        fun start() {
            if (listener != null) return
            val l = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) { main.post { if (listener === this) listener = null } }
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
                override fun onServiceFound(i: NsdServiceInfo) { main.post { queue.add(i); next() } }
                override fun onServiceLost(i: NsdServiceInfo) {
                    main.post { if (found.remove(i.serviceName) != null) onChange(found.values.toList()) }
                }
            }
            listener = l
            try { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, l) } catch (_: Exception) { listener = null }
        }

        fun stop() {
            val l = listener
            listener = null
            queue.clear()
            if (l != null) try { nsd.stopServiceDiscovery(l) } catch (_: Exception) {}
        }

        private fun next() {
            if (resolving || listener == null) return
            val i = queue.removeFirstOrNull() ?: return
            resolving = true
            try {
                @Suppress("DEPRECATION")
                nsd.resolveService(i, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, e: Int) { main.post { resolving = false; next() } }
                    override fun onServiceResolved(s: NsdServiceInfo) {
                        main.post {
                            resolving = false
                            val host = s.host?.hostAddress
                            if (host != null && listener != null && host != localIp()) {
                                val name = s.serviceName.removePrefix("Descargol · ").removePrefix("Descargol")
                                    .trim().ifEmpty { host }
                                found[s.serviceName] = Tv(name, host, s.port)
                                onChange(found.values.toList())
                            }
                            next()
                        }
                    }
                })
            } catch (_: Exception) {
                resolving = false
            }
        }
    }

    /** Manda el código a la tele. Devuelve el nombre de la tele si la tele lo aceptó; lanza excepción si no. Bloquea. */
    fun send(host: String, port: Int, input: String): String {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 4000)
            s.soTimeout = 5000
            val msg = JSONObject().put("v", 1).put("from", deviceName()).put("input", input).toString() + "\n"
            s.getOutputStream().apply { write(msg.toByteArray(Charsets.UTF_8)); flush() }
            val reply = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8)).readLine()
            val o = JSONObject(reply ?: "{}")
            if (!o.optBoolean("ok")) throw java.io.IOException("La tele no aceptó el código")
            return o.optString("name", host)
        }
    }
}
