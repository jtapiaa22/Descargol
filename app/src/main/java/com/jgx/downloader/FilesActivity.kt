package com.jgx.downloader

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/** Lista de archivos descargados: instalar, abrir o borrar. */
class FilesActivity : Activity() {

    companion object {
        /** Menos de esto libre: se avisa en rojo. */
        private const val LOW_SPACE = 500L * 1024 * 1024
        /** Ruta de un APK para instalar apenas se abre la pantalla (por ejemplo, recibido por LocalSend). */
        const val EXTRA_INSTALL = "install"
    }

    private lateinit var list: LinearLayout
    private lateinit var info: TextView
    private lateinit var empty: View
    private lateinit var btnClear: Button
    private lateinit var freeBox: View
    private lateinit var freeText: TextView
    /** Sube en cada render: así una lectura de APKs vieja no pisa la lista nueva. */
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_files)
        Ui.fitSystemBars(this)
        list = findViewById(R.id.list)
        info = findViewById(R.id.info)
        empty = findViewById(R.id.empty)
        btnClear = findViewById(R.id.btnClear)
        val back = findViewById<ImageButton>(R.id.btnBack)
        back.setOnClickListener { finish() }
        btnClear.setOnClickListener { clearAll() }
        freeBox = findViewById(R.id.freeBox)
        freeText = findViewById(R.id.freeText)
        val btnFree = findViewById<Button>(R.id.btnFree)
        btnFree.setOnClickListener { confirmFree() }
        Ui.zoomOnFocus(back, btnClear, btnFree)
    }

    override fun onResume() {
        super.onResume()
        Installer.listener = resultListener
        Installer.stateListener = stateListener
        Installer.onResume(this)
        render()
        renderInstall()
        // Instalar lo que pidió otra pantalla (una sola vez; solo archivos de nuestra carpeta).
        intent.getStringExtra(EXTRA_INSTALL)?.let { path ->
            intent.removeExtra(EXTRA_INSTALL)
            val f = File(path)
            if (f.exists() && f.parentFile?.canonicalPath == Store.dir(this).canonicalPath) Installer.install(this, f)
        }
    }

    override fun onDestroy() {
        if (Installer.listener === resultListener) Installer.listener = null
        if (Installer.stateListener === stateListener) Installer.stateListener = null
        installDialog?.dismiss()
        installDialog = null
        super.onDestroy()
    }

    private val resultListener: (Boolean, String) -> Unit = { _, _ -> if (!isDestroyed) render() }
    private val stateListener: () -> Unit = { renderInstall() }
    /** Instalación cuya ventana el usuario ocultó: no se vuelve a mostrar. */
    private var hiddenFor: File? = null
    private var installDialog: AlertDialog? = null
    private var installStatus: TextView? = null
    private var installBar: android.widget.ProgressBar? = null

    /** Ventana con el cargador mientras se instala (Android no muestra nada después de confirmar). */
    private fun renderInstall() {
        if (isFinishing || isDestroyed) return
        val f = Installer.current
        if (!Installer.isBusy() || f == null) {
            hiddenFor = null
            installDialog?.dismiss()
            installDialog = null
            return
        }
        if (hiddenFor == f) return
        if (installDialog == null) {
            val pad = Ui.dp(this, 22)
            val loader = LoaderView(this)
            val text = TextView(this).apply { textSize = 15f; setTextColor(getColor(R.color.text)) }
            val bar = android.widget.ProgressBar(this, null, 0, android.R.style.Widget_Material_ProgressBar_Horizontal).apply {
                max = 1000
                progressDrawable = getDrawable(R.drawable.progress)
                indeterminateTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.accent))
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(loader, LinearLayout.LayoutParams(Ui.dp(this@FilesActivity, 56), Ui.dp(this@FilesActivity, 56)))
                addView(text, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = Ui.dp(this@FilesActivity, 16)
                })
            }
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad / 2)
                addView(row)
                addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this@FilesActivity, 10)).apply {
                    topMargin = Ui.dp(this@FilesActivity, 18)
                })
            }
            val label = Installer.change?.label ?: Store.cachedApkInfo(f).second?.label ?: f.name
            val verb = when (Installer.change?.kind) {
                Store.Change.Kind.UPDATE -> "Actualizando"
                Store.Change.Kind.SAME -> "Reinstalando"
                else -> "Instalando"
            }
            installDialog = AlertDialog.Builder(this)
                .setTitle("$verb $label")
                .setView(box)
                .setPositiveButton("Ocultar") { _, _ -> hiddenFor = f } // la instalación sigue; al terminar avisa
                .setNegativeButton("Cancelar") { _, _ -> Installer.cancel() }
                .setCancelable(false)
                .show()
            installDialog?.setOnDismissListener { installDialog = null; installStatus = null; installBar = null }
            installStatus = text
            installBar = bar
        }
        val text = installStatus ?: return
        val bar = installBar ?: return
        val line = Installer.change?.describe()?.let { "\n\n$it" } ?: ""
        when (Installer.phase) {
            Installer.Phase.COPYING -> {
                text.text = "Preparando la instalación…  ${(Installer.copied * 100).toInt()}%$line"
                bar.isIndeterminate = false
                bar.progress = (Installer.copied * 1000).toInt()
            }
            Installer.Phase.CONFIRM -> { text.text = "Confirmá la instalación en la ventana de Android$line"; bar.isIndeterminate = true }
            Installer.Phase.INSTALLING -> {
                text.text = "Instalando…  puede tardar unos segundos. Ya no se puede cancelar.$line"
                bar.isIndeterminate = true
            }
            Installer.Phase.IDLE -> {}
        }
        // Una vez que Android está instalando, ya no se puede frenar: se saca el botón.
        installDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.visibility =
            if (Installer.canCancel()) View.VISIBLE else View.GONE
    }

    /** APKs que ya no hacen falta: la app está instalada en esa versión o en una más nueva. */
    private fun installedApks(files: List<File>): List<File> = files.filter { f ->
        if (!f.name.endsWith(".apk", true) || f == Installer.current) return@filter false
        val info = Store.cachedApkInfo(f).second ?: return@filter false
        Store.change(this, info).kind.let { it == Store.Change.Kind.SAME || it == Store.Change.Kind.DOWNGRADE }
    }

    private var freeable: List<File> = emptyList()

    private fun updateFree(files: List<File>) {
        freeable = installedApks(files)
        if (freeable.isEmpty()) {
            if (freeBox.hasFocus()) list.getChildAt(0)?.requestFocus()
            freeBox.visibility = View.GONE
            return
        }
        val n = freeable.size
        freeText.text = (if (n == 1) "1 APK es de una app que ya tenés instalada" else "$n APK son de apps que ya tenés instaladas") +
            ": ocupan ${Ui.size(freeable.sumOf { it.length() })}."
        freeBox.visibility = View.VISIBLE
    }

    private fun confirmFree() {
        val files = freeable
        if (files.isEmpty()) return
        val size = Ui.size(files.sumOf { it.length() })
        val names = files.joinToString("\n") { f ->
            val info = Store.cachedApkInfo(f).second ?: return@joinToString "• ${f.name}"
            val ch = Store.change(this, info)
            "• ${info.label} ${ch.toText}" + if (ch.kind == Store.Change.Kind.DOWNGRADE) " (más vieja que la tuya, ${ch.fromText})" else ""
        }
        AlertDialog.Builder(this)
            .setTitle("¿Borrar ${files.size} APK ($size)?")
            .setMessage("Son de apps que ya están instaladas en esta versión o en una más nueva. Las apps no se " +
                "desinstalan: solo se borran los archivos.\n\n$names")
            .setPositiveButton("Borrar") { _, _ ->
                files.forEach { it.delete() }
                Ui.toast(this, "Se liberaron $size")
                render()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun render() {
        val focusedName = (currentFocus?.tag as? File)?.name
        list.removeAllViews()
        val files = Store.files(this)
        val total = files.sumOf { it.length() }
        val free = Store.dir(this).usableSpace
        info.text = "${files.size} archivo${if (files.size == 1) "" else "s"} · ${Ui.size(total)} · " +
            "libre ${Ui.size(free)}" + if (free < LOW_SPACE) "  ·  queda poco espacio" else ""
        info.setTextColor(getColor(if (free < LOW_SPACE) R.color.error else R.color.text_dim))
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        findViewById<View>(R.id.hint).visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
        btnClear.isEnabled = files.isNotEmpty()

        val inflater = LayoutInflater.from(this)
        var toFocus: View? = null
        val missing = ArrayList<File>()
        for (f in files) {
            val v = inflater.inflate(R.layout.item_row, list, false)
            v.tag = f
            val isApk = f.name.endsWith(".apk", true)
            val (known, apk) = if (isApk) Store.cachedApkInfo(f) else (true to null)
            if (!known) missing.add(f)
            fill(v, f, apk)
            v.findViewById<TextView>(R.id.badge).text = Ui.ago(f.lastModified())
            v.setOnClickListener { Ui.openFile(this, f) }
            v.setOnLongClickListener { menu(f, if (isApk) Store.cachedApkInfo(f).second else null); true }
            list.addView(v)
            if (f.name == focusedName) toFocus = v
        }
        (toFocus ?: list.getChildAt(0))?.requestFocus()
        updateFree(files)

        // Leer cada APK (nombre, versión, ícono) tarda: se hace aparte y la fila se completa al terminar.
        if (missing.isEmpty()) return
        val gen = ++generation
        val app = applicationContext
        Thread {
            for (f in missing) {
                if (gen != generation || isDestroyed) return@Thread
                val apk = Store.apkInfo(app, f)
                runOnUiThread {
                    if (gen != generation || isDestroyed) return@runOnUiThread
                    for (i in 0 until list.childCount) {
                        val v = list.getChildAt(i)
                        if (v.tag == f) fill(v, f, apk)
                    }
                }
            }
            runOnUiThread { if (gen == generation && !isDestroyed) updateFree(files) }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    /** Completa una fila: con los datos del APK si los hay; si no, el nombre del archivo. */
    private fun fill(v: View, f: File, apk: Store.ApkInfo?) {
        val icon = v.findViewById<ImageView>(R.id.icon)
        val l1 = v.findViewById<TextView>(R.id.line1)
        val l2 = v.findViewById<TextView>(R.id.line2)
        if (apk != null) {
            apk.icon?.let { icon.setImageDrawable(it); icon.setPadding(0, 0, 0, 0) }
            l1.text = apk.label
            val ch = Store.change(this, apk)
            val state = when (ch.kind) {
                Store.Change.Kind.NEW -> ""
                Store.Change.Kind.SAME -> "  ·  instalada"
                Store.Change.Kind.UPDATE -> "  ·  actualización (tenés ${ch.fromText})"
                Store.Change.Kind.DOWNGRADE -> "  ·  anterior (tenés ${ch.fromText})"
            }
            l2.text = "v${apk.version}  ·  ${Ui.size(f.length())}$state"
        } else {
            icon.setImageResource(R.drawable.ic_file)
            l1.text = f.name
            l2.text = Ui.size(f.length())
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_MENU) {
            val f = currentFocus
            if (f != null && f.parent === list) { f.performLongClick(); return true }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun menu(f: File, apk: Store.ApkInfo?) {
        val opts = ArrayList<Pair<String, () -> Unit>>()
        if (apk != null) {
            opts.add("Instalar" to { Installer.install(this, f) })
            opts.add("Instalar (método alternativo)" to { Installer.legacyInstall(this, f) })
            if (Store.installedVersion(this, apk.pkg) != null) opts.add("Abrir app" to { Ui.launchApp(this, apk.pkg) })
        } else {
            opts.add("Abrir" to { Ui.openFile(this, f) })
        }
        opts.add("Eliminar" to { confirmDelete(f) })
        AlertDialog.Builder(this)
            .setTitle(apk?.label ?: f.name)
            .setItems(opts.map { it.first }.toTypedArray()) { _, i -> opts[i].second() }
            .show()
    }

    private fun confirmDelete(f: File) {
        AlertDialog.Builder(this)
            .setTitle("¿Eliminar ${f.name}?")
            .setPositiveButton("Eliminar") { _, _ -> f.delete(); render() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun clearAll() {
        AlertDialog.Builder(this)
            .setTitle("¿Borrar todas las descargas?")
            .setMessage("Se liberará espacio. Las apps ya instaladas no se desinstalan.")
            .setPositiveButton("Borrar todo") { _, _ ->
                Store.dir(this).listFiles()?.forEach { it.delete() }
                render()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
