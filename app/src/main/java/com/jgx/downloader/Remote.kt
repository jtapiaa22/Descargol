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
                    val line = readLine(BufferedReader(InputStreamReader(it.getInputStream(), Charsets.UTF_8)))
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
