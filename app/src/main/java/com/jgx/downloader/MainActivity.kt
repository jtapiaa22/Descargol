package com.jgx.downloader

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

class MainActivity : Activity() {

    private companion object {
        const val STATE_CODE = "code"
        const val STATE_URL_MODE = "urlMode"
    }

    private lateinit var codeDisplay: TextView
    private lateinit var urlBox: View
    private lateinit var urlInput: EditText
    private lateinit var keypad: LinearLayout
    private lateinit var tabCode: TextView
    private lateinit var tabUrl: TextView
    private lateinit var recentList: LinearLayout
    private lateinit var recentEmpty: View
    private lateinit var btnClearRecents: View
    private var firstKey: View? = null
    private val keyViews = HashMap<String, View>()
    private lateinit var btnUpdate: Button
    private var checking = false

    private var receiver: Remote.Receiver? = null
    private var localSend: LocalSend? = null
    private var remoteHint: TextView? = null
    private var remoteBox: View? = null
    private var remoteQr: ImageView? = null
    /** Dirección del QR que se muestra: se rehace solo si cambia la IP. */
    private var qrUrl: String? = null

    private val code = StringBuilder()
    private var urlMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        Ui.fitSystemBars(this)
        // Descargas a medias abandonadas y APKs viejos de Descargol: se borran aparte, sin frenar el inicio.
        if (savedInstanceState == null) {
            val app = applicationContext
            Thread { try { Store.cleanup(app) } catch (_: Exception) {} }.apply { priority = Thread.MIN_PRIORITY }.start()
        }
        codeDisplay = findViewById(R.id.codeDisplay)
        urlBox = findViewById(R.id.urlBox)
        urlInput = findViewById(R.id.urlInput)
        keypad = findViewById(R.id.keypad)
        tabCode = findViewById(R.id.tabCode)
        tabUrl = findViewById(R.id.tabUrl)
        recentList = findViewById(R.id.recentList)
        recentEmpty = findViewById(R.id.recentEmpty)
        btnClearRecents = findViewById(R.id.btnClearRecents)
        btnClearRecents.setOnClickListener { confirmClearRecents() }

        findViewById<TextView>(R.id.version).text = "v" + Updater.currentVersion(this)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnUpdate.setOnClickListener { checkUpdates(manual = true) }
        Ui.zoomOnFocus(btnUpdate)
        if (Updater.shouldAutoCheck(this)) checkUpdates(manual = false)

        applyLayout(resources.configuration)

        // Pegar: pensado para celulares; en Android TV casi nunca hay algo en el portapapeles.
        val btnPaste = findViewById<Button>(R.id.btnPaste)
        val isTv = (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
        if (isTv || !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) {
            btnPaste.visibility = View.GONE
        } else {
            btnPaste.setOnClickListener { paste() }
            Ui.zoomOnFocus(btnPaste)
        }
        codeDisplay.setOnLongClickListener { paste(); true }

        // Enviar del celular a la tele: el celular manda, la tele (o pantalla sin táctil) recibe. Se decide por el
        // lado más corto de la pantalla, no por la orientación: un celular acostado sigue siendo celular.
        val isPhone = !isTv && packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) &&
            resources.configuration.smallestScreenWidthDp < 600
        if (isPhone) {
            val btnSend = findViewById<Button>(R.id.btnSend)
            btnSend.visibility = View.VISIBLE
            btnSend.setOnClickListener { sendToTv() }
        } else {
            remoteHint = findViewById(R.id.remoteHint)
            remoteBox = findViewById(R.id.remoteBox)
            remoteQr = findViewById(R.id.remoteQr)
            receiver = Remote.Receiver(this) { input, from -> onRemote(input, from) }
            localSend = LocalSend(this, localSendUi)
        }

        tabCode.setOnClickListener { setMode(false) }
        tabUrl.setOnClickListener { setMode(true) }
        findViewById<Button>(R.id.btnGo).setOnClickListener { go() }
        // Igual que la tecla de borrar del código: un toque borra una letra, mantener presionado borra todo.
        val btnUrlErase = findViewById<Button>(R.id.btnUrlErase)
        btnUrlErase.setOnClickListener {
            urlInput.setText(urlInput.text.dropLast(1))
            urlInput.setSelection(urlInput.length())
        }
        btnUrlErase.setOnLongClickListener { urlInput.setText(""); true }
        Ui.zoomOnFocus(btnUrlErase)
        urlInput.setOnEditorActionListener { _, id, ev ->
            if (id == EditorInfo.IME_ACTION_GO || id == EditorInfo.IME_ACTION_DONE ||
                ev?.keyCode == KeyEvent.KEYCODE_ENTER && ev.action == KeyEvent.ACTION_UP) {
                go(); true
            } else false
        }
        val btnFiles = findViewById<Button>(R.id.btnFiles)
        val btnBrowser = findViewById<Button>(R.id.btnBrowser)
        btnFiles.setOnClickListener { startActivity(Intent(this, FilesActivity::class.java)) }
        btnBrowser.setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
        Ui.zoomOnFocus(btnFiles, btnBrowser, findViewById(R.id.btnGo), tabCode, tabUrl)

        // Lo escrito sobrevive si Android recrea la pantalla (el texto de la URL lo guarda el propio EditText).
        savedInstanceState?.getString(STATE_CODE)?.let { code.append(it); renderCode() }
        setMode(savedInstanceState?.getBoolean(STATE_URL_MODE) ?: false)
        handleShare(intent)
        if (savedInstanceState == null) firstKey?.requestFocus()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CODE, code.toString())
        outState.putBoolean(STATE_URL_MODE, urlMode)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyLayout(newConfig) // al girar no se recrea la pantalla (configChanges): se reacomoda acá
    }

    private var layoutKey: String? = null
    private var baseCodeHeight = 0
    private var baseCodeSize = 0f

    /** Dos columnas en pantallas anchas acostadas; una columna si no. El teclado se estira en pantallas altas. */
    private fun applyLayout(cfg: Configuration) {
        val wide = cfg.screenWidthDp >= 600 && cfg.screenWidthDp > cfg.screenHeightDp
        val rowDp = if (wide) ((cfg.screenHeightDp - 320) / 4).coerceIn(50, 84) else 58
        val key = "$wide/$rowDp"
        if (key == layoutKey) return
        layoutKey = key
        val content = findViewById<LinearLayout>(R.id.content)
        val panelInput = findViewById<View>(R.id.panelInput)
        val panelSide = findViewById<View>(R.id.panelSide)
        val wrap = LinearLayout.LayoutParams.WRAP_CONTENT
        if (wide) {
            content.orientation = LinearLayout.HORIZONTAL
            panelInput.layoutParams = LinearLayout.LayoutParams(0, wrap, 1.1f)
            panelSide.layoutParams = LinearLayout.LayoutParams(0, wrap, 1f).apply { marginStart = Ui.dp(this@MainActivity, 24) }
        } else {
            content.orientation = LinearLayout.VERTICAL
            panelInput.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap)
            panelSide.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, wrap).apply {
                topMargin = Ui.dp(this@MainActivity, 20)
            }
        }
        if (baseCodeHeight == 0) { baseCodeHeight = codeDisplay.layoutParams.height; baseCodeSize = codeDisplay.textSize }
        if (rowDp >= 64) {
            codeDisplay.layoutParams = codeDisplay.layoutParams.apply { height = Ui.dp(this@MainActivity, 80) }
            codeDisplay.textSize = 44f
        } else {
            codeDisplay.layoutParams = codeDisplay.layoutParams.apply { height = baseCodeHeight }
            codeDisplay.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, baseCodeSize)
        }
        // El teclado se arma de nuevo con la altura de fila nueva; si tenía el foco, lo recupera la misma tecla.
        val focusedKey = (currentFocus?.parent?.parent === keypad).let { inKeypad ->
            if (inKeypad) (currentFocus as? Button)?.let { it.contentDescription?.toString() ?: it.text.toString() } else null
        }
        keypad.removeAllViews()
        buildKeypad(rowDp)
        if (focusedKey != null) keyViews[focusedKey]?.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        renderRecents()
        localSend?.start()
        receiver?.let {
            it.start()
            val ip = Remote.localIp()
            remoteBox?.visibility = if (ip != null) View.VISIBLE else View.GONE
            if (ip != null) showQr("http://$ip:${Remote.PORT}")
        }
    }

    override fun onPause() {
        receiver?.stop()
        localSend?.stop() // si está recibiendo, se apaga recién al terminar
        super.onPause()
    }

    // ------------------------------------------------------------------ recibir con LocalSend

    private var lsDialog: AlertDialog? = null
    private var lsBar: ProgressBar? = null
    private var lsText: TextView? = null

    private val localSendUi = object : LocalSend.Listener {
        override fun onOffer(offer: LocalSend.Offer, answer: (Boolean) -> Unit) {
            if (isFinishing || isDestroyed) { answer(false); return }
            lsDialog?.dismiss()
            val n = offer.items.size
            val list = offer.items.take(8).joinToString("\n") { "• ${it.name}  (${Ui.size(maxOf(0L, it.size))})" } +
                if (n > 8) "\n… y ${n - 8} más" else ""
            var answered = false
            fun reply(a: Boolean) { if (!answered) { answered = true; answer(a) } }
            lsDialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("${offer.from} quiere mandarte ${if (n == 1) "un archivo" else "$n archivos"}")
                .setMessage("$list\n\nTotal: ${Ui.size(offer.total)}")
                .setPositiveButton("Aceptar") { _, _ -> reply(true); showReceiving(offer) }
                .setNegativeButton("Rechazar") { _, _ -> reply(false) }
                .setOnCancelListener { reply(false) }
                .show()
        }

        override fun onProgress(offer: LocalSend.Offer, done: Long) {
            val bar = lsBar ?: return
            val pct = if (offer.total > 0) (done * 100 / offer.total).toInt() else 0
            bar.isIndeterminate = offer.total <= 0
            bar.progress = pct
            lsText?.text = "${Ui.size(done)} de ${Ui.size(offer.total)}  ·  $pct%"
        }

        override fun onFinished(offer: LocalSend.Offer, saved: List<java.io.File>, error: String?) {
            lsDialog?.dismiss()
            lsDialog = null
            lsBar = null
            lsText = null
            if (isFinishing || isDestroyed) return
            if (error != null) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(if (error.startsWith("Se canceló")) "Envío cancelado" else "No se pudo recibir")
                    .setMessage(if (saved.isEmpty()) error else "$error\n\nLlegaron bien: ${saved.joinToString(", ") { it.name }}")
                    .setPositiveButton("Aceptar", null).show()
                return
            }
            if (saved.isEmpty()) return // rechazado o sin respuesta
            val apk = saved.singleOrNull()?.takeIf { it.name.endsWith(".apk", true) }
            val b = AlertDialog.Builder(this@MainActivity)
                .setTitle(if (saved.size == 1) "Recibiste ${saved[0].name}" else "Recibiste ${saved.size} archivos")
                .setMessage("De ${offer.from}  ·  ${Ui.size(saved.sumOf { it.length() })}\nQuedaron en Mis archivos.")
                .setNegativeButton("Cerrar", null)
            if (apk != null) {
                // Se instala desde Mis archivos, que muestra el cargador, el botón Cancelar y el resultado.
                b.setPositiveButton("Instalar") { _, _ ->
                    startActivity(Intent(this@MainActivity, FilesActivity::class.java)
                        .putExtra(FilesActivity.EXTRA_INSTALL, apk.absolutePath))
                }
                b.setNeutralButton("Mis archivos") { _, _ -> startActivity(Intent(this@MainActivity, FilesActivity::class.java)) }
            } else {
                b.setPositiveButton("Mis archivos") { _, _ -> startActivity(Intent(this@MainActivity, FilesActivity::class.java)) }
            }
            b.show()
        }

        override fun onText(text: String, from: String) {
            if (isFinishing || isDestroyed) return
            val input = Remote.clean(text)
            if (input != null) { onRemote(input, from); return }
            AlertDialog.Builder(this@MainActivity).setTitle("Mensaje de $from").setMessage(text)
                .setPositiveButton("Aceptar", null).show()
        }
    }

    private fun showReceiving(offer: LocalSend.Offer) {
        val pad = Ui.dp(this, 22)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; isIndeterminate = true }
        val txt = TextView(this).apply { setTextColor(getColor(R.color.text_dim)); textSize = 14f; text = "Esperando el primer archivo…" }
        box.addView(bar)
        box.addView(txt)
        lsBar = bar
        lsText = txt
        lsDialog = AlertDialog.Builder(this)
            .setTitle("Recibiendo de ${offer.from}")
            .setView(box)
            .setNegativeButton("Cancelar") { _, _ -> localSend?.cancel() }
            .setCancelable(false)
            .show()
    }

    // ------------------------------------------------------------------ envío celular → tele

    private fun showQr(url: String) {
        if (url == qrUrl) return
        qrUrl = url
        val box = Ui.dp(this, 150)
        // Módulos de píxeles enteros (sin suavizar) para que la cámara lo lea bien en cualquier tele.
        val modules = (Qr.encode(url)?.size ?: 25) + 8
        val bmp = Qr.bitmap(url, maxOf(1, box / modules))
        remoteQr?.setImageBitmap(bmp)
        remoteQr?.visibility = if (bmp != null) View.VISIBLE else View.GONE
        val text = android.text.SpannableStringBuilder()
        text.append("Mandá un link desde cualquier celular, también iPhone", android.text.style.ForegroundColorSpan(getColor(R.color.text)), 0)
        text.append("\n\nEscaneá el código con la cámara y pegá ahí el link o el código. O entrá a ")
        text.append(url.removePrefix("http://"), android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0)
        text.append(" desde el navegador.\n\nCon Descargol en el teléfono también podés tocar «Enviar a la tele». " +
            "Y con LocalSend podés mandarle archivos: aparece como «${Remote.deviceName()}».")
        remoteHint?.text = text
    }

    /** La tele recibió un código: lo muestra y abre la vista previa (nunca descarga sola). */
    private var lastRemote = 0L

    private fun onRemote(input: String, from: String) {
        if (isFinishing) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRemote < 3000) return
        lastRemote = now
        if (Resolver.isCode(input)) {
            setMode(false); code.setLength(0); code.append(input); renderCode()
        } else {
            setMode(true); urlInput.setText(input)
        }
        startActivity(Intent(this, DownloadActivity::class.java)
            .putExtra(DownloadActivity.EXTRA_INPUT, input)
            .putExtra(DownloadActivity.EXTRA_FROM, from))
    }

    private fun currentInput(): String? =
        if (urlMode) urlInput.text.toString().trim().ifEmpty { null } else code.toString().ifEmpty { null }

    private fun sendToTv() {
        val input = Remote.clean(currentInput())
        if (input == null) { Ui.toast(this, "Escribí o pegá un código primero"); return }

        val tvs = ArrayList<Remote.Tv>()
        val labels = ArrayList<String>()
        val adapter = android.widget.ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        val last = getSharedPreferences("jgx", 0).getString("last_tv", null)
        var finder: Remote.Finder? = null

        val pad = Ui.dp(this, 22)
        val msg = TextView(this).apply {
            setPadding(pad, pad / 2, pad, pad / 2)
            textSize = 14f
            text = "Buscando en tu red wifi…"
        }
        val list = android.widget.ListView(this).apply { this.adapter = adapter }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(msg)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Enviar a la tele")
            .setView(box)
            .setNeutralButton("Escribir IP", null)
            .setNegativeButton("Cancelar", null)
            .create()
        fun refresh(found: List<Remote.Tv>) {
            tvs.clear(); tvs.addAll(found)
            if (last != null && found.none { it.host == last }) tvs.add(Remote.Tv("Última tele usada", last, Remote.PORT))
            labels.clear(); labels.addAll(tvs.map { "${it.name}  ·  ${it.host}" })
            adapter.notifyDataSetChanged()
            if (found.isNotEmpty()) msg.text = "Tocá la tele a la que querés mandar el código:"
        }
        list.setOnItemClickListener { _, _, pos, _ ->
            val tv = tvs.getOrNull(pos) ?: return@setOnItemClickListener
            dialog.dismiss(); deliver(tv.host, tv.port, input)
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { dialog.dismiss(); askIp(input) }
        }
        dialog.setOnDismissListener { finder?.stop() }
        refresh(emptyList())
        dialog.show()
        finder = Remote.Finder(this) { refresh(it) }.also { it.start() }
        // Si en unos segundos no aparece nada, explicamos qué revisar.
        msg.postDelayed({
            if (dialog.isShowing && tvs.none { it.host != last || it.name != "Última tele usada" }) {
                msg.text = "No encuentro ninguna tele. Revisá que tenga Descargol abierto (versión 1.0.7 o más nueva) " +
                    "y que esté en la misma red wifi. También podés escribir la IP que aparece en la tele."
            }
        }, 6000)
    }

    private fun askIp(input: String) {
        val et = EditText(this)
        et.hint = "Ej: 192.168.1.4"
        et.inputType = android.text.InputType.TYPE_CLASS_PHONE
        et.setText(getSharedPreferences("jgx", 0).getString("last_tv", ""))
        val pad = Ui.dp(this, 20)
        val box = android.widget.FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(et) }
        AlertDialog.Builder(this)
            .setTitle("IP de la tele")
            .setMessage("Aparece abajo a la derecha en la pantalla de Descargol de la tele.")
            .setView(box)
            .setPositiveButton("Enviar") { _, _ ->
                val ip = et.text.toString().trim()
                if (ip.isNotEmpty()) deliver(ip, Remote.PORT, input)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun deliver(host: String, port: Int, input: String) {
        Ui.toast(this, "Enviando…")
        Thread {
            val r = try { Result.success(Remote.send(host, port, input)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                r.onSuccess { name ->
                    getSharedPreferences("jgx", 0).edit().putString("last_tv", host).apply()
                    Ui.toast(this, "Enviado a $name ✓  Confirmá la descarga en la tele.")
                }.onFailure {
                    Ui.toast(this, "No se pudo enviar a $host. ¿La tele tiene Descargol abierto?")
                }
            }
        }.start()
    }

    private fun handleShare(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val url = Regex("https?://\\S+").find(text)?.value ?: text.trim()
        setMode(true)
        urlInput.setText(url)
    }

    // ------------------------------------------------------------------ teclado

    private fun buildKeypad(rowDp: Int) {
        keypad.clipChildren = false
        (keypad.parent as? android.view.ViewGroup)?.clipChildren = false
        val rows = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("⌫", "0", "IR"))
        for (r in rows) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.clipChildren = false // que el zoom de la tecla enfocada no se corte en los bordes
            keypad.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, rowDp)))
            for (k in r) {
                val b = Button(this, null, 0, R.style.Key)
                b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    val m = Ui.dp(this@MainActivity, if (rowDp >= 64) 8 else 5); setMargins(m, m, m, m)
                }
                b.text = k
                b.isAllCaps = false
                if (rowDp >= 64) b.textSize = minOf(34f, rowDp * 0.42f)
                when (k) {
                    "⌫" -> {
                        b.text = ""
                        b.setCompoundDrawablesWithIntrinsicBounds(0, 0, 0, 0)
                        b.foreground = getDrawable(R.drawable.ic_backspace)
                        b.foregroundGravity = Gravity.CENTER
                        b.contentDescription = "Borrar"
                        b.setOnClickListener { backspace() }
                        b.setOnLongClickListener { code.setLength(0); renderCode(); true }
                    }
                    "IR" -> {
                        b.text = "Ir"
                        b.setBackgroundResource(R.drawable.bg_btn_primary)
                        b.setOnClickListener { go() }
                    }
                    else -> b.setOnClickListener { type(k[0]) }
                }
                Ui.zoomOnFocus(b, scale = 1.08f)
                row.addView(b)
                keyViews[b.contentDescription?.toString() ?: b.text.toString()] = b
                if (k == "1") firstKey = b
            }
        }
    }

    private fun type(c: Char) {
        if (code.length >= 12) return
        code.append(c); renderCode()
    }

    private fun backspace() {
        if (code.isNotEmpty()) code.setLength(code.length - 1)
        renderCode()
    }

    private fun renderCode() {
        codeDisplay.text = code
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Teclas numéricas del control remoto / teclado físico escriben el código directo.
        if (!urlMode && event.action == KeyEvent.ACTION_DOWN && currentFocus !is EditText) {
            val k = event.keyCode
            when {
                k in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { type('0' + (k - KeyEvent.KEYCODE_0)); return true }
                k in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> {
                    type('0' + (k - KeyEvent.KEYCODE_NUMPAD_0)); return true
                }
                k == KeyEvent.KEYCODE_DEL -> { backspace(); return true }
                k == KeyEvent.KEYCODE_NUMPAD_ENTER -> { go(); return true }
            }
        }
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_MENU) {
            val f = currentFocus
            if (f != null && f.parent === recentList) { f.performLongClick(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Pega un código o un enlace desde el portapapeles y elige la pestaña que corresponde. */
    private fun paste() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString()?.trim() else null
        if (text.isNullOrEmpty()) { Ui.toast(this, "El portapapeles está vacío"); return }

        val found = parseClipboard(text)
        when {
            found == null -> Ui.toast(this, "Lo copiado no es un código ni un enlace")
            Resolver.isCode(found) -> {
                setMode(false)
                code.setLength(0); code.append(found); renderCode()
                Ui.toast(this, "Código $found pegado. Tocá Ir.")
            }
            else -> {
                setMode(true)
                urlInput.setText(found)
                urlInput.setSelection(found.length)
            }
        }
    }

    /** Devuelve un código (solo números) o una URL a partir del texto copiado; null si no hay nada útil. */
    private fun parseClipboard(text: String): String? {
        // go.aftvnews.com/12345 o aftv.news/12345 → código
        Regex("(?:aftvnews\\.com|aftv\\.news)/(\\d{1,12})\\b", RegexOption.IGNORE_CASE).find(text)?.let { return it.groupValues[1] }
        // "12 345" o "12345" → código
        val compact = text.replace(Regex("\\s"), "")
        if (compact.matches(Regex("\\d{1,12}"))) return compact
        // enlace
        Regex("https?://\\S+", RegexOption.IGNORE_CASE).find(text)?.let { return it.value.trimEnd('.', ',', ')', ']') }
        if (!text.contains(' ') && Resolver.normalizeUrl(text) != null && text.contains('.')) return text
        // un único número dentro de un texto ("Código: 12345")
        val runs = Regex("\\d{3,12}").findAll(text).map { it.value }.toList()
        if (runs.size == 1) return runs[0]
        return null
    }

    private fun setMode(url: Boolean) {
        urlMode = url
        tabCode.isSelected = !url
        tabUrl.isSelected = url
        codeDisplay.visibility = if (url) View.GONE else View.VISIBLE
        keypad.visibility = if (url) View.GONE else View.VISIBLE
        urlBox.visibility = if (url) View.VISIBLE else View.GONE
        if (!url) {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(urlInput.windowToken, 0)
        }
    }

    private fun go() {
        if (urlMode) {
            val text = urlInput.text.toString().trim()
            if (text.isEmpty()) { Ui.toast(this, "Escribí una dirección"); return }
            if (Resolver.isCode(text)) { DownloadActivity.start(this, text); return }
            // Enlace del acortador de AFTVnews: se trata como código (así queda en Recientes como "Código …").
            Resolver.codeFromUrl(text)?.let { DownloadActivity.start(this, it); return }
            if (Resolver.normalizeUrl(text) == null) { Ui.toast(this, "La dirección no es válida"); return }
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(urlInput.windowToken, 0)
            DownloadActivity.start(this, text)
        } else {
            if (code.isEmpty()) {
                Ui.toast(this, "Ingresá un código")
                codeDisplay.animate().translationX(18f).setDuration(60).withEndAction {
                    codeDisplay.animate().translationX(0f).setDuration(120).start()
                }.start()
                return
            }
            DownloadActivity.start(this, code.toString())
        }
    }

    // ------------------------------------------------------------------ actualizaciones

    private fun checkUpdates(manual: Boolean) {
        if (checking) return
        checking = true
        if (manual) Ui.toast(this, "Buscando actualizaciones…")
        Thread {
            val result = try { Result.success(Updater.check(this)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                checking = false
                if (isFinishing) return@runOnUiThread
                val rel = result.getOrNull()
                when {
                    result.isFailure -> if (manual) {
                        val e = result.exceptionOrNull()
                        Ui.toast(this, if (e is Net.HttpError && e.code == 404) "Todavía no hay versiones publicadas"
                            else "No se pudo buscar actualizaciones. Revisá la conexión.")
                    }
                    rel == null -> if (manual) Ui.toast(this, "Ya tenés la última versión (v${Updater.currentVersion(this)})")
                    else -> {
                        btnUpdate.setBackgroundResource(R.drawable.bg_btn_primary)
                        btnUpdate.text = "Nueva v${rel.version}"
                        if (manual || !Updater.wasDismissed(this, rel.version)) showUpdate(rel)
                    }
                }
            }
        }.start()
    }

    private fun showUpdate(rel: Updater.Release) {
        val msg = StringBuilder()
        msg.append("Tenés la v").append(Updater.currentVersion(this)).append(". ")
        if (rel.size > 0) msg.append("La descarga pesa ").append(Ui.size(rel.size)).append(".")
        if (rel.notes.isNotBlank()) msg.append("\n\nNovedades:\n").append(rel.notes.replace(Regex("(?m)^#+\\s*"), ""))
        AlertDialog.Builder(this)
            .setTitle("Nueva versión ${rel.version} disponible")
            .setMessage(msg)
            .setPositiveButton("Actualizar") { _, _ ->
                startActivity(Intent(this, DownloadActivity::class.java)
                    .putExtra(DownloadActivity.EXTRA_URL, rel.apkUrl)
                    .putExtra(DownloadActivity.EXTRA_NO_HISTORY, true))
            }
            .setNegativeButton("Más tarde") { _, _ -> Updater.dismiss(this, rel.version) }
            .show()
    }

    // ------------------------------------------------------------------ recientes

    private fun renderRecents() {
        // Al volver de una descarga la lista se arma de nuevo: el foco del control queda en el mismo elemento.
        val focused = currentFocus?.takeIf { it.parent === recentList }
        val focusedInput = focused?.tag as? String
        val focusedIndex = focused?.let { recentList.indexOfChild(it) } ?: -1
        recentList.removeAllViews()
        val items = Store.history(this).take(6)
        recentEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        if (items.isEmpty() && btnClearRecents.hasFocus()) firstKey?.requestFocus()
        btnClearRecents.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        val inflater = LayoutInflater.from(this)
        for (e in items) {
            val v = inflater.inflate(R.layout.item_row, recentList, false)
            val isCode = Resolver.isCode(e.input)
            v.findViewById<TextView>(R.id.line1).text =
                if (isCode) "Código ${e.input}" else e.input.removePrefix("https://").removePrefix("http://")
            v.findViewById<TextView>(R.id.line2).text = e.name
            v.findViewById<TextView>(R.id.badge).text = Ui.ago(e.time)
            v.setOnClickListener { DownloadActivity.start(this, e.input) }
            v.setOnLongClickListener { recentMenu(e); true }
            v.tag = e.input
            recentList.addView(v)
        }
        if (focusedIndex >= 0) {
            val again = (0 until recentList.childCount).map { recentList.getChildAt(it) }.firstOrNull { it.tag == focusedInput }
                ?: recentList.getChildAt(minOf(focusedIndex, recentList.childCount - 1))
            (again ?: firstKey)?.requestFocus()
        }
    }

    private fun recentMenu(e: Store.Entry) {
        AlertDialog.Builder(this)
            .setTitle(if (Resolver.isCode(e.input)) "Código ${e.input}" else e.name)
            .setItems(arrayOf("Descargar de nuevo", "Editar", "Quitar de recientes", "Borrar todos los recientes")) { _, which ->
                when (which) {
                    0 -> DownloadActivity.start(this, e.input)
                    1 -> if (Resolver.isCode(e.input)) {
                        setMode(false); code.setLength(0); code.append(e.input); renderCode(); firstKey?.requestFocus()
                    } else {
                        setMode(true); urlInput.setText(e.input); urlInput.requestFocus()
                    }
                    2 -> { Store.forget(this, e.input); renderRecents() }
                    3 -> confirmClearRecents()
                }
            }
            .show()
    }

    private fun confirmClearRecents() {
        AlertDialog.Builder(this)
            .setTitle("¿Borrar todos los recientes?")
            .setMessage("Se quitan de la lista los códigos y enlaces usados. Los archivos descargados no se borran.")
            .setPositiveButton("Borrar") { _, _ -> Store.clearHistory(this); renderRecents() }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
