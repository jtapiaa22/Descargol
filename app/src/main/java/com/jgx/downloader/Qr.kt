package com.jgx.downloader

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Generador de códigos QR mínimo, sin librerías (el APK tiene que seguir pesando menos de 200 KB).
 *
 * Solo lo que hace falta para la dirección de la tele ("http://192.168.1.8:47811"): modo bytes, corrección
 * de errores nivel L y versiones 1 a 5 (hasta 106 bytes). En esas versiones con nivel L hay un único bloque
 * Reed-Solomon, así que no hace falta intercalar bloques. Sigue la norma ISO/IEC 18004.
 */
object Qr {
    /** Bytes de datos y de corrección por versión (índice = versión; nivel L, un bloque). */
    private val DATA = intArrayOf(0, 19, 34, 55, 80, 108)
    private val ECC = intArrayOf(0, 7, 10, 15, 20, 26)

    private val EXP = IntArray(512)
    private val LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            EXP[i] = x
            LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) EXP[i] = EXP[i - 255]
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else EXP[LOG[a] + LOG[b]]

    /** Resto de dividir los datos por el polinomio generador: los bytes de corrección. */
    private fun reedSolomon(data: IntArray, n: Int): IntArray {
        var g = intArrayOf(1) // coeficientes del más alto al más bajo
        for (i in 0 until n) {
            val ng = IntArray(g.size + 1)
            for (j in g.indices) {
                ng[j] = ng[j] xor g[j]
                ng[j + 1] = ng[j + 1] xor mul(g[j], EXP[i])
            }
            g = ng
        }
        val res = IntArray(n)
        for (d in data) {
            val f = d xor res[0]
            System.arraycopy(res, 1, res, 0, n - 1)
            res[n - 1] = 0
            for (j in 0 until n) res[j] = res[j] xor mul(g[j + 1], f)
        }
        return res
    }

    /** Matriz de módulos, [fila][columna], true = negro. Null si el texto no entra en la versión 5. */
    fun encode(text: String): Array<BooleanArray>? {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val ver = (1..5).firstOrNull { 12 + bytes.size * 8 <= DATA[it] * 8 } ?: return null

        // Datos: modo bytes (0100), largo en 8 bits, los bytes, terminador y relleno.
        val bits = ArrayList<Boolean>()
        fun put(v: Int, n: Int) { for (i in n - 1 downTo 0) bits.add((v ushr i) and 1 == 1) }
        put(4, 4)
        put(bytes.size, 8)
        for (b in bytes) put(b.toInt() and 0xFF, 8)
        val cap = DATA[ver] * 8
        put(0, minOf(4, cap - bits.size))
        while (bits.size % 8 != 0) bits.add(false)
        var pad = 0
        while (bits.size < cap) put(if (pad++ % 2 == 0) 0xEC else 0x11, 8)
        val data = IntArray(DATA[ver]) { i -> (0 until 8).fold(0) { acc, j -> (acc shl 1) or if (bits[i * 8 + j]) 1 else 0 } }
        val all = data + reedSolomon(data, ECC[ver])

        val size = 17 + 4 * ver
        val m = Array(size) { BooleanArray(size) }
        val fn = Array(size) { BooleanArray(size) } // módulos fijos (no llevan datos ni máscara)
        fun set(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; fn[y][x] = true }

        // Patrones de búsqueda (las tres esquinas) con su borde blanco.
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val d = maxOf(Math.abs(dx), Math.abs(dy))
                    set(x, y, d != 2 && d != 4)
                }
            }
        }
        // Líneas de sincronización.
        for (i in 0 until size) {
            if (!fn[6][i]) set(i, 6, i % 2 == 0)
            if (!fn[i][6]) set(6, i, i % 2 == 0)
        }
        // Patrón de alineación (versiones 2 a 5 tienen uno solo).
        if (ver >= 2) {
            val p = 4 * ver + 10
            for (dy in -2..2) for (dx in -2..2) set(p + dx, p + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
        }
        // Reservar el lugar del formato (se escribe al final) y el módulo oscuro fijo.
        drawFormat(m, fn, size, 0)

        // Datos en zigzag, de a dos columnas, de derecha a izquierda.
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val y = if ((right + 1) and 2 == 0) size - 1 - vert else vert
                    if (!fn[y][x] && i < all.size * 8) {
                        m[y][x] = (all[i ushr 3] ushr (7 - (i and 7))) and 1 == 1
                        i++
                    }
                }
            }
            right -= 2
        }

        // Se prueban las 8 máscaras y queda la que deja el dibujo más fácil de leer.
        var best: Array<BooleanArray>? = null
        var bestScore = Int.MAX_VALUE
        for (mask in 0 until 8) {
            val t = Array(size) { m[it].copyOf() }
            for (y in 0 until size) for (x in 0 until size) if (!fn[y][x] && flip(mask, x, y)) t[y][x] = !t[y][x]
            drawFormat(t, fn, size, mask)
            val s = penalty(t)
            if (s < bestScore) { bestScore = s; best = t }
        }
        return best
    }

    private fun flip(mask: Int, x: Int, y: Int): Boolean = when (mask) {
        0 -> (x + y) % 2 == 0
        1 -> y % 2 == 0
        2 -> x % 3 == 0
        3 -> (x + y) % 3 == 0
        4 -> (x / 3 + y / 2) % 2 == 0
        5 -> x * y % 2 + x * y % 3 == 0
        6 -> (x * y % 2 + x * y % 3) % 2 == 0
        else -> ((x + y) % 2 + x * y % 3) % 2 == 0
    }

    /** Nivel de corrección (L = 01) y máscara, con su código BCH, en las dos copias. */
    private fun drawFormat(m: Array<BooleanArray>, fn: Array<BooleanArray>, size: Int, mask: Int) {
        val data = (1 shl 3) or mask
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        fun bit(i: Int) = (bits ushr i) and 1 == 1
        fun set(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; fn[y][x] = true }
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6))
        set(8, 8, bit(7))
        set(7, 8, bit(8))
        for (i in 9..14) set(14 - i, 8, bit(i))
        for (i in 0..7) set(size - 1 - i, 8, bit(i))
        for (i in 8..14) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true)
    }

    /** Penalización simplificada de la norma: rachas largas, bloques de 2x2 y equilibrio de negro/blanco. */
    private fun penalty(m: Array<BooleanArray>): Int {
        val n = m.size
        var p = 0
        for (a in 0 until n) {
            var runR = 1
            var runC = 1
            for (b in 1 until n) {
                if (m[a][b] == m[a][b - 1]) { runR++; if (runR == 5) p += 3 else if (runR > 5) p++ } else runR = 1
                if (m[b][a] == m[b - 1][a]) { runC++; if (runC == 5) p += 3 else if (runC > 5) p++ } else runC = 1
            }
        }
        var dark = 0
        for (y in 0 until n) for (x in 0 until n) {
            if (m[y][x]) dark++
            if (x > 0 && y > 0 && m[y][x] == m[y - 1][x] && m[y][x] == m[y][x - 1] && m[y][x] == m[y - 1][x - 1]) p += 3
        }
        p += Math.abs(dark * 20 - n * n * 10) / (n * n) * 10
        return p
    }

    /** Imagen lista para mostrar: módulos de [scale] píxeles y margen blanco de 4 módulos (lo pide la norma). */
    fun bitmap(text: String, scale: Int): Bitmap? {
        val m = encode(text) ?: return null
        val n = m.size + 8
        val px = IntArray(n * n * scale * scale) { Color.WHITE }
        val w = n * scale
        for (y in m.indices) for (x in m.indices) if (m[y][x]) {
            for (dy in 0 until scale) for (dx in 0 until scale) px[((y + 4) * scale + dy) * w + (x + 4) * scale + dx] = Color.BLACK
        }
        return Bitmap.createBitmap(px, w, w, Bitmap.Config.ARGB_8888)
    }
}
