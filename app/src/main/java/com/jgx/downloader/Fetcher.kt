package com.jgx.downloader

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Baja un archivo a [part], con varias conexiones a la vez si el servidor lo permite.
 *
 * La conexión que ya estaba abierta ([first]) es la principal: lee desde el byte 0 y, si el servidor no
 * acepta más conexiones, sigue sola hasta el final. Las demás son ayudantes: bajan otros tramos y, si
 * fallan, devuelven lo que les faltaba. Cuando una termina, le saca la mitad a la que va más atrasada.
 *
 * No depende de Android, así se puede probar en la PC.
 */
class Fetcher(
    private val first: Net.Res,
    private val sourceUrl: String,
    private val headers: Map<String, String>,
    private val part: File,
    private val connections: Int = 4,
    private val cancelled: () -> Boolean,
    /** Bytes bajados y número de reintento en curso (0 = todo bien). Se llama unas 4 veces por segundo. */
    private val progress: (done: Long, retry: Int) -> Unit,
    /** Identifica la descarga (el código o el enlace que escribió el usuario) para poder continuarla otro día. */
    private val key: String = sourceUrl
) {
    class Cancelled : IOException()

    /** El servidor no devolvió el tramo pedido. */
    private class Refused : IOException("El servidor no permite continuar la descarga")

    /** Error que no se arregla reintentando (por ejemplo, disco lleno). */
    private class Fatal(cause: IOException) : IOException(cause.message, cause)

    private companion object {
        const val PARALLEL_FROM = 8L * 1024 * 1024
        const val BUFFER = 64 * 1024
        /** Mínimo que se le saca a otra conexión. Tiene que ser mayor que BUFFER: así nunca se pisa una lectura en curso. */
        const val MIN_STEAL = 256L * 1024
        const val MAX_RETRIES = 4
        val CONTENT_RANGE = Regex("bytes\\s+(\\d+)-\\d*/(\\d+|\\*)", RegexOption.IGNORE_CASE)
        const val SAVE_EVERY_MS = 3000L
        const val STATE_HEADER = "descargol-resume 1"
    }

    private val total = first.length
    private val stateFile = Resume.stateFile(part)
    /** Si el archivo cambió en el servidor, con If-Range responde el archivo entero en vez de un tramo que no encaja. */
    private val validator: String? =
        first.conn.getHeaderField("ETag")?.takeIf { it.startsWith("\"") } ?: first.conn.getHeaderField("Last-Modified")

    /**
     * Devuelve los bytes bajados. Si se cancela, borra [part] y lanza la excepción. Si falla por otra causa,
     * deja [part] y un archivo de estado para que una próxima descarga de la misma [key] siga desde ahí
     * (ver [Resume.find]); si no se puede continuar, lo borra.
     */
    fun fetch(): Long {
        var keep = false
        try {
            var parallel = connections > 1 && total >= PARALLEL_FROM &&
                first.conn.getHeaderField("Accept-Ranges")?.trim()?.lowercase() != "none"
            var pending = loadPending()
            var res: Net.Res? = first
            if (pending == null) { part.delete(); stateFile.delete() } else { first.close(); res = null } // la principal pide su tramo
            var restarts = 0
            while (true) {
                val pass = Pass(res, parallel, pending)
                val finished = try {
                    pass.run()
                } catch (e: Cancelled) {
                    throw e
                } catch (e: Exception) {
                    keep = pass.saved
                    throw e
                }
                if (finished) {
                    stateFile.delete()
                    keep = true
                    return pass.done
                }
                // No se pudo continuar desde donde quedó: de nuevo desde cero y con una sola conexión.
                part.delete()
                stateFile.delete()
                pending = null
                if (++restarts > MAX_RETRIES) throw IOException("La conexión se corta y el servidor no permite continuar la descarga")
                parallel = false
                res = reopen()
            }
        } finally {
            if (!keep) {
                part.delete()
                stateFile.delete()
            }
        }
    }

    /** Tramos que faltan según el estado guardado, o null si no hay nada válido para continuar. */
    private fun loadPending(): List<Seg>? {
        val st = Resume.read(stateFile) ?: return null
        // Sin ETag/Last-Modified no hay cómo saber si el archivo del servidor sigue siendo el mismo: de cero.
        val ok = total > 0 && st.key == key && st.total == total && part.exists() &&
            validator != null && st.validator == validator
        if (!ok) return null
        return st.pending.map { Seg(it.first, it.last + 1) }.ifEmpty { null }
    }

    private fun reopen(): Net.Res {
        var attempt = 0
        while (true) {
            if (cancelled()) throw Cancelled()
            try {
                return checkWhole(Net.open(sourceUrl, headers))
            } catch (e: Refused) {
                throw IOException("El enlace expiró o el archivo cambió. Probá de nuevo")
            } catch (e: IOException) {
                if (e is Net.HttpError && !e.temporary() || ++attempt > MAX_RETRIES) throw e
                progress(0, attempt)
                Thread.sleep(1500L * attempt)
            }
        }
    }

    private fun checkWhole(r: Net.Res): Net.Res {
        if (r.code == 200 && !r.isHtml() && (total <= 0 || r.length <= 0 || r.length == total)) return r
        r.close()
        throw Refused()
    }

    private fun Net.HttpError.temporary() = code >= 500 || code == 429 || code == 408

    /**
     * Tramo [pos, end) que falta bajar. Se lee y modifica con el lock tomado.
     * Con [skipTo], la principal llega hasta pos descartando lo que ya está bajado, sin cambiar de conexión.
     */
    private class Seg(var pos: Long, var end: Long, var busy: Boolean = false, val skipTo: Boolean = false) {
        val left: Long get() = end - pos
    }

    /** Un intento de bajar el archivo entero. */
    private inner class Pass(private val initial: Net.Res?, private val parallel: Boolean, resume: List<Seg>?) {
        private val lock = Object()
        private val segs = ArrayList<Seg>()
        private val open = HashSet<Net.Res>()
        @Volatile private var stop = false
        private var finished = false
        private var restart = false
        private var error: Exception? = null
        private var rangeOk = false // el servidor ya devolvió bien al menos un tramo
        private var limited = false // rechazó una conexión extra: no insistimos, hay servidores que bloquean la IP
        private var accepted = 0    // ayudantes que ya lograron conectarse
        private var retry = 0
        var done = 0L
            private set
        /** Se guardó al menos una vez el estado: lo bajado se puede aprovechar en otro intento. */
        var saved = false
            private set
        private val resumed = resume

        /** Anota en disco qué tramos faltan. Primero toma la foto, después fuerza la escritura y recién ahí la guarda. */
        fun save() {
            if (total <= 0) return
            val left = synchronized(lock) { segs.filter { it.left > 0 }.map { it.pos..(it.end - 1) } }
            try {
                RandomAccessFile(part, "rw").use { it.fd.sync() }
                Resume.write(stateFile, State(key, total, validator, left))
                saved = true
            } catch (_: Exception) {
            }
        }

        /** true si terminó; false si hay que empezar de cero. */
        fun run(): Boolean {
            val n = if (parallel) connections else 1
            if (resumed != null) {
                segs.addAll(resumed)
                done = total - resumed.sumOf { it.left }
            } else if (total <= 0) segs.add(Seg(0, Long.MAX_VALUE))
            else for (i in 0 until n) segs.add(Seg(total * i / n, total * (i + 1) / n))
            segs[0].busy = true
            initial?.let { open.add(it) }
            val threads = ArrayList<Thread>()
            var lastSave = System.nanoTime()
            var failed = false
            try {
                threads.add(spawn { reader(segs[0]) })
                // Las ayudantes se suman de a una: la siguiente arranca cuando el servidor aceptó a la anterior.
                if (parallel) threads.add(spawn { reader(null) })
                var helpers = 1
                while (true) {
                    var d = 0L
                    var r = 0
                    var more = false
                    synchronized(lock) {
                        if (!finished && !restart && error == null) lock.wait(250)
                        if (cancelled()) throw Cancelled()
                        error?.let { throw it }
                        if (finished) return true
                        if (restart) return false
                        d = done
                        r = retry
                        if (parallel && !limited && accepted == helpers && helpers < connections - 1) {
                            more = true
                            helpers++
                        }
                    }
                    if (more) threads.add(spawn { reader(null) })
                    progress(d, r)
                    if (System.nanoTime() - lastSave > SAVE_EVERY_MS * 1_000_000) {
                        save()
                        lastSave = System.nanoTime()
                    }
                }
            } catch (e: InterruptedException) {
                throw Cancelled()
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                failed = true
                throw e
            } finally {
                val ended = synchronized(lock) {
                    stop = true
                    lock.notifyAll()
                    open.toList().also { open.clear() }
                }
                ended.forEach { it.close() } // corta las lecturas que estén esperando datos
                if (!finished) threads.forEach { try { it.join(500) } catch (_: InterruptedException) {} }
                if (failed) save() // lo ya bajado sirve para el próximo intento
            }
        }

        private fun spawn(block: () -> Unit) = Thread({
            try {
                block()
            } catch (e: Exception) {
                fail(e)
            }
        }, "fetch").also { it.isDaemon = true; it.start() }

        private fun fail(e: Exception) = synchronized(lock) {
            if (error == null) error = e
            lock.notifyAll()
        }

        /** Conexión principal si recibe [head] (el primer tramo); si no, ayudante. */
        private fun reader(head: Seg?) {
            val main = head != null
            var next = head
            var conn: Net.Res? = if (main) initial else null
            var at = 0L                                   // byte en el que está la conexión
            var until = if (main) Long.MAX_VALUE else 0L  // hasta dónde puede leer
            var fails = 0
            var mark = 0L
            var joined = false
            val buf = ByteArray(BUFFER)
            val out = RandomAccessFile(part, "rw")
            try {
                while (true) {
                    val seg = next ?: claim(main, if (conn != null) at else -1, until == Long.MAX_VALUE) ?: return
                    next = null
                    var got = 0L
                    try {
                        val (from, to) = synchronized(lock) { seg.pos to seg.end }
                        if (seg.skipTo && conn != null && until == Long.MAX_VALUE) {
                            while (at < from) {
                                val n = conn.conn.inputStream.read(buf, 0, minOf(buf.size.toLong(), from - at).toInt())
                                if (stop) return
                                if (n < 0) throw EOFException("La descarga quedó incompleta")
                                at += n
                            }
                        }
                        if (conn == null || at != from || until < to) {
                            val reopening = conn != null
                            conn?.let { drop(it) }
                            conn = null
                            // Si el servidor limita las conexiones, le damos tiempo a registrar que cerramos esta.
                            if (reopening && synchronized(lock) { limited }) pause(700)
                            conn = connect(from, to, main)
                            at = from
                            until = to
                            synchronized(lock) {
                                if (from > 0) rangeOk = true
                                if (!main && !joined) { joined = true; accepted++ }
                                lock.notifyAll()
                            }
                        }
                        val input = conn.conn.inputStream
                        while (true) {
                            val want = synchronized(lock) { minOf(buf.size.toLong(), seg.left).toInt() }
                            if (want <= 0) break
                            val n = input.read(buf, 0, want)
                            if (stop) return
                            if (n < 0) {
                                if (total > 0) throw EOFException("La descarga quedó incompleta")
                                synchronized(lock) { seg.end = seg.pos } // tamaño desconocido: este es el final
                                break
                            }
                            try {
                                out.seek(at)
                                out.write(buf, 0, n)
                            } catch (e: IOException) {
                                throw Fatal(e)
                            }
                            at += n
                            got += n
                            synchronized(lock) {
                                seg.pos += n
                                done += n
                                if (main) retry = 0
                            }
                        }
                        if (!main) fails = 0
                        release(seg)
                    } catch (e: Exception) { // incluye los errores raros que tira HttpURLConnection al cortarse
                        conn?.let { drop(it) }
                        conn = null
                        release(seg)
                        if (stop) return
                        if (e is Fatal) return fail(e)
                        val noRange = e is Refused || e is Net.HttpError && !e.temporary()
                        if (!main) {
                            if (got > 0) fails = 0
                            if (noRange || e is Net.HttpError) {
                                synchronized(lock) { limited = true }
                                // Si ya venía bajando, puede ser por la que acaba de cerrar: un solo intento más.
                                if (noRange || !joined || ++fails > 1) return
                            } else if (++fails > 3) return
                            pause(1000L * fails)
                            continue
                        }
                        synchronized(lock) {
                            // Si se avanzó desde el último corte, los reintentos se cuentan de nuevo.
                            if (done - mark >= MIN_STEAL) fails = 0
                            mark = done
                            fails++
                            if (noRange && !rangeOk || fails > MAX_RETRIES) {
                                if (e is Refused || e is Net.HttpError) restart = true else if (error == null) error = e
                                lock.notifyAll()
                                return
                            }
                            retry = fails
                        }
                        pause(1500L * fails)
                    }
                }
            } finally {
                conn?.let { drop(it) }
                try { out.close() } catch (_: IOException) {}
            }
        }

        /** Próximo tramo para bajar, o null si no queda nada para esta conexión. [at]: dónde está parada, -1 si está cerrada. */
        private fun claim(main: Boolean, at: Long, original: Boolean): Seg? = synchronized(lock) {
            while (!stop && !finished) {
                val pending = segs.filter { it.left > 0 }
                if (main && at >= 0 && !rangeOk) {
                    // Todavía no sabemos si el servidor acepta tramos: no soltamos la conexión original. Si la
                    // ayudante de al lado sigue esperando respuesta, seguimos nosotros con su parte.
                    pending.find { it.pos == at }?.let { old ->
                        if (!old.busy) return old.also { it.busy = true }
                        return Seg(old.pos, old.end, busy = true).also { segs.add(it); old.end = old.pos }
                    }
                }
                val free = pending.filter { !it.busy }
                if (main && at >= 0 && original && free.none { it.pos == at }) {
                    // Algunos servidores frenan solo las conexiones extra. Si la ayudante de adelante avanzó poco,
                    // conviene conservar la original, que es rápida, y saltear lo que aquella ya bajó.
                    val ahead = pending.filter { it.pos > at }.minByOrNull { it.pos }
                    if (ahead != null) {
                        val from = ahead.pos + if (ahead.busy) MIN_STEAL else 0
                        if (2 * (from - at) <= ahead.end - from) {
                            return Seg(from, ahead.end, busy = true, skipTo = true).also { segs.add(it); ahead.end = from }
                        }
                    }
                }
                (free.find { it.pos == at } ?: free.minByOrNull { it.pos })?.let { return it.also { s -> s.busy = true } }
                val slow = pending.filter { total > 0 && it.left >= 2 * MIN_STEAL }.maxByOrNull { it.left }
                if (slow != null && rangeOk && !limited) {
                    val mid = slow.pos + slow.left / 2
                    return Seg(mid, slow.end, busy = true).also { segs.add(it); slow.end = mid }
                }
                if (!main) return null
                lock.wait(1000) // la principal espera por si una ayudante devuelve su tramo
            }
            null
        }

        private fun release(seg: Seg) = synchronized(lock) {
            seg.busy = false
            if (segs.all { it.left <= 0 }) finished = true
            lock.notifyAll()
        }

        private fun pause(ms: Long) = synchronized(lock) {
            val limit = System.nanoTime() + ms * 1_000_000
            while (!stop && !finished) {
                val left = (limit - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                lock.wait(left)
            }
        }

        private fun drop(r: Net.Res) {
            synchronized(lock) { open.remove(r) }
            r.close()
        }

        private fun connect(from: Long, to: Long, main: Boolean): Net.Res {
            val r = try {
                request(first.url, from, to)
            } catch (e: IOException) {
                // El enlace final puede ser temporal: la principal prueba también con el original.
                if (!main || first.url == sourceUrl || e !is Refused && e !is Net.HttpError) throw e
                request(sourceUrl, from, to)
            }
            synchronized(lock) { if (!stop) { open.add(r); return r } }
            r.close()
            throw Cancelled()
        }

        private fun request(url: String, from: Long, to: Long): Net.Res {
            if (from == 0L) return checkWhole(Net.open(url, headers))
            val h = if (validator != null) headers + ("If-Range" to validator) else headers
            val r = Net.open(url, h, from, if (to == Long.MAX_VALUE) -1 else to - 1)
            // Solo sirve si es exactamente el tramo pedido del mismo archivo; si no, lo corromperíamos.
            val m = r.conn.getHeaderField("Content-Range")?.let { CONTENT_RANGE.find(it) }
            val size = m?.groupValues?.get(2)?.toLongOrNull()
            if (r.code == 206 && !r.isHtml() && m != null && m.groupValues[1].toLongOrNull() == from &&
                (total <= 0 || size == null || size == total)) return r
            r.close()
            throw Refused()
        }
    }

    /** Estado guardado junto al .part para continuar una descarga cortada. [pending]: tramos que faltan. */
    class State(val key: String, val total: Long, val validator: String?, val pending: List<LongRange>)

    /** Descarga que se puede continuar: el .part y cuánto ya tiene. */
    class Resumable(val part: File, val done: Long, val total: Long)

    object Resume {
        fun stateFile(part: File) = File(part.path + ".info")

        /** Busca en [dir] una descarga cortada de [key] con el mismo tamaño total. */
        fun find(dir: File, key: String, total: Long): Resumable? {
            if (total <= 0) return null
            for (f in dir.listFiles() ?: return null) {
                if (!f.name.endsWith(".part.info")) continue
                val st = read(f) ?: continue
                val part = File(f.path.removeSuffix(".info"))
                if (st.key == key && st.total == total && st.validator != null && part.exists()) {
                    return Resumable(part, total - st.pending.sumOf { it.last - it.first + 1 }, total)
                }
            }
            return null
        }

        fun read(f: File): State? = try {
            val lines = f.readLines(Charsets.UTF_8)
            if (lines.size < 5 || lines[0] != STATE_HEADER) null
            else {
                val total = lines[2].toLong()
                val ranges = lines[4].split(' ').filter { it.isNotBlank() }.map {
                    val (a, b) = it.split('-').map(String::toLong)
                    require(a in 0..b && b < total)
                    a..b
                }
                State(lines[1], total, lines[3].ifEmpty { null }, ranges)
            }
        } catch (_: Exception) {
            null
        }

        fun write(f: File, st: State) {
            val oneLine = { s: String -> s.replace('\n', ' ').replace('\r', ' ') }
            val text = listOf(
                STATE_HEADER, oneLine(st.key), st.total.toString(), oneLine(st.validator ?: ""),
                st.pending.joinToString(" ") { "${it.first}-${it.last}" }
            ).joinToString("\n")
            val tmp = File(f.path + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(f)) { f.delete(); if (!tmp.renameTo(f)) throw IOException("No se pudo guardar el estado") }
        }
    }
}
