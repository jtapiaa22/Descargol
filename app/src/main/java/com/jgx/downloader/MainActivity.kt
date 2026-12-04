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
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var codeDisplay: TextView
    private lateinit var urlBox: View
    private lateinit var urlInput: EditText
    private lateinit var keypad: LinearLayout
    private lateinit var tabCode: TextView
    private lateinit var tabUrl: TextView
    private lateinit var recentList: LinearLayout
    private lateinit var recentEmpty: View
    private var firstKey: View? = null
    private lateinit var btnUpdate: Button
    private var checking = false

    private val code = StringBuilder()
    private var urlMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        codeDisplay = findViewById(R.id.codeDisplay)
        urlBox = findViewById(R.id.urlBox)
        urlInput = findViewById(R.id.urlInput)
        keypad = findViewById(R.id.keypad)
        tabCode = findViewById(R.id.tabCode)
        tabUrl = findViewById(R.id.tabUrl)
        recentList = findViewById(R.id.recentList)
        recentEmpty = findViewById(R.id.recentEmpty)

        findViewById<TextView>(R.id.version).text = "v" + Updater.currentVersion(this)
        btnUpdate = findViewById(R.id.btnUpdate)
        btnUpdate.setOnClickListener { checkUpdates(manual = true) }
        Ui.zoomOnFocus(btnUpdate)
        if (Updater.shouldAutoCheck(this)) checkUpdates(manual = false)

        val wide = resources.configuration.let { it.screenWidthDp >= 600 && it.screenWidthDp > it.screenHeightDp }
        if (wide) {
            findViewById<LinearLayout>(R.id.content).orientation = LinearLayout.HORIZONTAL
            findViewById<View>(R.id.panelInput).layoutParams =
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
            findViewById<View>(R.id.panelSide).layoutParams =
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = Ui.dp(this@MainActivity, 24)
                }
        } else {
            (findViewById<View>(R.id.panelSide).layoutParams as LinearLayout.LayoutParams).topMargin =
                Ui.dp(this, 20)
        }
        // En TV/monitor el teclado se estira para aprovechar la altura de la pantalla.
        val rowDp = if (wide) ((resources.configuration.screenHeightDp - 320) / 4).coerceIn(50, 84) else 58
        if (rowDp >= 64) {
            codeDisplay.layoutParams.height = Ui.dp(this, 80)
            codeDisplay.textSize = 44f
        }
        buildKeypad(rowDp)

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

        tabCode.setOnClickListener { setMode(false) }
        tabUrl.setOnClickListener { setMode(true) }
        findViewById<Button>(R.id.btnGo).setOnClickListener { go() }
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

        setMode(false)
        handleShare(intent)
        if (savedInstanceState == null) firstKey?.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    override fun onResume() {
        super.onResume()
        renderRecents()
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
        // aftv.news/12345 → código
        Regex("aftv\\.news/(\\d{1,12})\\b", RegexOption.IGNORE_CASE).find(text)?.let { return it.groupValues[1] }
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
        recentList.removeAllViews()
        val items = Store.history(this).take(6)
        recentEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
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
            recentList.addView(v)
        }
    }

    private fun recentMenu(e: Store.Entry) {
        AlertDialog.Builder(this)
            .setTitle(if (Resolver.isCode(e.input)) "Código ${e.input}" else e.name)
            .setItems(arrayOf("Descargar de nuevo", "Editar", "Quitar de recientes")) { _, which ->
                when (which) {
                    0 -> DownloadActivity.start(this, e.input)
                    1 -> if (Resolver.isCode(e.input)) {
                        setMode(false); code.setLength(0); code.append(e.input); renderCode(); firstKey?.requestFocus()
                    } else {
                        setMode(true); urlInput.setText(e.input); urlInput.requestFocus()
                    }
                    2 -> { Store.forget(this, e.input); renderRecents() }
                }
            }
            .show()
    }
}
