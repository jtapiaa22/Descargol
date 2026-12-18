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

    private lateinit var list: LinearLayout
    private lateinit var info: TextView
    private lateinit var empty: View
    private lateinit var btnClear: Button
    /** Sube en cada render: así una lectura de APKs vieja no pisa la lista nueva. */
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_files)
        list = findViewById(R.id.list)
        info = findViewById(R.id.info)
        empty = findViewById(R.id.empty)
        btnClear = findViewById(R.id.btnClear)
        val back = findViewById<ImageButton>(R.id.btnBack)
        back.setOnClickListener { finish() }
        btnClear.setOnClickListener { clearAll() }
        Ui.zoomOnFocus(back, btnClear)
    }

    override fun onResume() {
        super.onResume()
        Installer.resumePending(this)
        render()
    }

    private fun render() {
        val focusedName = (currentFocus?.tag as? File)?.name
        list.removeAllViews()
        val files = Store.files(this)
        val total = files.sumOf { it.length() }
        info.text = "${files.size} archivo${if (files.size == 1) "" else "s"} · ${Ui.size(total)} · " +
            "libre ${Ui.size(Store.dir(this).usableSpace)}"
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
            val installed = Store.installedVersion(this, apk.pkg)
            val state = when {
                installed == null -> ""
                installed >= apk.versionCode -> "  ·  instalada"
                else -> "  ·  actualización"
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
