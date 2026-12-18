package com.jgx.downloader

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import java.io.File

/**
 * Instalación de APKs sin AndroidX: usa PackageInstaller (sesiones) y, si falla,
 * el intent clásico con un ContentProvider propio.
 *
 * Una instalación pasa por [Phase]: se copia el APK al sistema (puede tardar con apps grandes), Android pide
 * confirmación y después instala sin mostrar nada. Las pantallas muestran un cargador mientras tanto.
 */
object Installer {
    enum class Phase { IDLE, COPYING, CONFIRM, INSTALLING }

    /** Se llama en el hilo principal con el resultado de la última instalación. */
    var listener: ((ok: Boolean, msg: String) -> Unit)? = null
    /** Se llama en el hilo principal cuando cambia [phase] o el avance de la copia. */
    var stateListener: (() -> Unit)? = null

    /** Todo esto se lee y se cambia solo en el hilo principal. */
    var phase = Phase.IDLE
        private set
    /** Archivo que se está instalando (null si [phase] es IDLE). */
    var current: File? = null
        private set
    /** Qué versión había y cuál se instala (null si no se pudo leer el APK). */
    var change: Store.Change? = null
        private set
    /** Avance de la copia al sistema, de 0 a 1 (en [Phase.COPYING]). */
    var copied = 0f
        private set

    private var sessionId = -1
    /** Android mostró su ventana de confirmación: al volver a la app, ya está instalando. */
    private var confirmShown = false
    private var app: Context? = null

    /** APK a instalar cuando el usuario vuelva de habilitar el permiso (solo si fue a la configuración). */
    private var pending: File? = null
    private var pendingAt = 0L
    private const val PENDING_FOR_MS = 10 * 60 * 1000L
    private val main = Handler(Looper.getMainLooper())

    /** APK a instalar cuando el usuario vuelva de desinstalar la versión más nueva que tenía. */
    private var afterUninstall: Pair<File, String>? = null
    private var afterUninstallAt = 0L

    fun isBusy() = phase != Phase.IDLE

    /** El usuario canceló: la copia se corta y la sesión (si llegó a crearse) se descarta. */
    @Volatile private var cancelled = false
    /** Sesiones canceladas: si Android igual pide confirmación para alguna, no se muestra. */
    private val cancelledSessions = java.util.Collections.synchronizedSet(HashSet<Int>())

    /**
     * Se puede cancelar mientras se copia el APK y mientras Android espera la confirmación. Una vez que el usuario
     * tocó "Instalar" en la ventana de Android ([Phase.INSTALLING]), Android no deja frenarla.
     */
    fun canCancel() = phase == Phase.COPYING || phase == Phase.CONFIRM

    fun cancel() {
        if (!canCancel()) return
        cancelled = true
        abandon(sessionId)
        finish(false, "Instalación cancelada")
    }

    private fun abandon(id: Int) {
        if (id < 0) return
        cancelledSessions.add(id)
        try { app?.packageManager?.packageInstaller?.abandonSession(id) } catch (_: Exception) {}
    }

    internal fun wasCancelled(id: Int) = id in cancelledSessions

    fun install(act: Activity, file: File) {
        if (isBusy()) {
            Ui.toast(act, "Ya se está instalando una app, esperá a que termine")
            return
        }
        val ch = Store.apkInfo(act, file)?.let { Store.change(act, it) }
        if (ch?.kind == Store.Change.Kind.DOWNGRADE) {
            askUninstall(act, file, ch)
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            pending = null
            AlertDialog.Builder(act)
                .setTitle("Permitir instalaciones")
                .setMessage("Para instalar apps, Android necesita que habilites \"Instalar apps desconocidas\" " +
                    "para Descargol. Se abrirá la configuración: activalo y volvé con Atrás.")
                .setPositiveButton("Abrir configuración") { _, _ ->
                    pending = file
                    pendingAt = SystemClock.elapsedRealtime()
                    openUnknownSources(act)
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val ctx = act.applicationContext
        app = ctx
        current = file
        change = ch
        copied = 0f
        confirmShown = false
        cancelled = false
        setPhase(Phase.COPYING)
        Thread {
            try {
                val id = sessionInstall(ctx, file)
                main.post {
                    // Si se canceló justo mientras se confirmaba la sesión, se descarta igual.
                    if (cancelled) { abandon(id); return@post }
                    sessionId = id
                    if (phase == Phase.COPYING) setPhase(Phase.CONFIRM)
                }
            } catch (e: Exception) {
                main.post {
                    if (cancelled) return@post // lo cortó el usuario: no probamos el método alternativo
                    reset()
                    legacyInstall(act, file)
                }
            }
        }.start()
    }

    /**
     * Llamar en onResume. Si veníamos de habilitar el permiso, reintenta. Si veníamos de la ventana de
     * confirmación de Android, la instalación sigue por detrás: pasa a [Phase.INSTALLING].
     */
    fun onResume(act: Activity) {
        if (phase == Phase.CONFIRM && confirmShown) {
            setPhase(Phase.INSTALLING)
            watch()
        }
        afterUninstall?.let { (f, pkg) ->
            afterUninstall = null
            // Si de verdad la desinstaló (y hace poco), seguimos con la instalación que quería hacer.
            if (SystemClock.elapsedRealtime() - afterUninstallAt < PENDING_FOR_MS && f.exists() &&
                Store.installed(act, pkg) == null) install(act, f)
        }
        val f = pending ?: return
        if (SystemClock.elapsedRealtime() - pendingAt > PENDING_FOR_MS || !f.exists()) {
            pending = null // pasó mucho tiempo o ya no está: no instalamos algo que el usuario no espera
            return
        }
        if (Build.VERSION.SDK_INT >= 26 && act.packageManager.canRequestPackageInstalls()) {
            pending = null
            install(act, f)
        }
    }

    /**
     * Android no deja instalar una versión anterior encima de una más nueva: hay que desinstalar la actual
     * (y se pierden sus datos). Lo explicamos y, si acepta, abrimos el desinstalador.
     */
    private fun askUninstall(act: Activity, file: File, ch: Store.Change) {
        AlertDialog.Builder(act)
            .setTitle("Es una versión anterior")
            .setMessage("De ${ch.label} tenés la ${ch.fromText}, y este archivo es la ${ch.toText}, que es más vieja.\n\n" +
                "Android no deja instalar una versión anterior encima de una más nueva. Para hacerlo, primero hay que " +
                "desinstalar la que tenés (se borran sus datos y su configuración). Después se instala esta sola.")
            .setPositiveButton("Desinstalar la actual") { _, _ ->
                try {
                    @Suppress("DEPRECATION")
                    act.startActivity(Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:${ch.pkg}")))
                    afterUninstall = file to ch.pkg
                    afterUninstallAt = SystemClock.elapsedRealtime()
                } catch (_: Exception) {
                    Ui.toast(act, "No se pudo abrir el desinstalador")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun setPhase(p: Phase) {
        phase = p
        stateListener?.invoke()
    }

    private fun reset() {
        main.removeCallbacks(watcher)
        current = null
        change = null
        sessionId = -1
        confirmShown = false
        setPhase(Phase.IDLE)
    }

    /**
     * Respaldo por si Android no avisa el resultado (pasa en algunos equipos si se cierra la ventana de
     * confirmación con Atrás): si la sesión desaparece y no llegó nada, se mira si la app quedó instalada.
     */
    private var missing = 0
    private var watchStart = 0L
    private val watcher = object : Runnable {
        override fun run() {
            if (phase != Phase.INSTALLING) return
            val ctx = app ?: return
            val info = try { ctx.packageManager.packageInstaller.getSessionInfo(sessionId) } catch (_: Exception) { null }
            missing = if (info == null) missing + 1 else 0
            when {
                missing >= 2 -> finishUnknown(ctx)
                SystemClock.elapsedRealtime() - watchStart > 10 * 60 * 1000L -> finish(false, "La instalación no respondió")
                else -> main.postDelayed(this, 1500)
            }
        }
    }

    private fun watch() {
        missing = 0
        watchStart = SystemClock.elapsedRealtime()
        main.removeCallbacks(watcher)
        main.postDelayed(watcher, 1500)
    }

    private fun finishUnknown(ctx: Context) {
        val f = current
        val info = f?.let { Store.apkInfo(ctx, it) }
        val installed = info?.let { Store.installedVersion(ctx, it.pkg) }
        if (info != null && installed != null && installed >= info.versionCode) finish(true, "Instalada")
        else finish(false, "Instalación cancelada")
    }

    private fun openUnknownSources(act: Activity) {
        val tries = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${act.packageName}")),
            Intent(Settings.ACTION_SECURITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (i in tries) {
            try {
                act.startActivity(i); return
            } catch (_: Exception) {
            }
        }
        Ui.toast(act, "No se pudo abrir la configuración")
    }

    /** Copia el APK a una sesión nueva y la confirma. Devuelve el id de la sesión. Corre fuera del hilo principal. */
    private fun sessionInstall(ctx: Context, file: File): Int {
        val pi = ctx.packageManager.packageInstaller
        // Sesiones nuestras que quedaron colgadas (por ejemplo, si se cerró la app a mitad): ocupan espacio.
        for (s in pi.mySessions) try { pi.abandonSession(s.sessionId) } catch (_: Exception) {}
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val size = file.length()
        params.setSize(size)
        val id = pi.createSession(params)
        val session = pi.openSession(id)
        try {
            session.openWrite("base.apk", 0, size).use { out ->
                file.inputStream().use { input ->
                    val buf = ByteArray(256 * 1024)
                    var done = 0L
                    var lastPost = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (cancelled) throw java.io.IOException("cancelada")
                        out.write(buf, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastPost > 100 && size > 0) {
                            lastPost = now
                            val f = done.toFloat() / size
                            main.post { if (phase == Phase.COPYING) { copied = f; stateListener?.invoke() } }
                        }
                    }
                }
                session.fsync(out)
            }
            if (cancelled) throw java.io.IOException("cancelada")
            val intent = Intent(ctx, InstallReceiver::class.java).putExtra("path", file.absolutePath)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
            val p = PendingIntent.getBroadcast(ctx, id, intent, flags)
            session.commit(p.intentSender)
            return id
        } catch (e: Exception) {
            session.abandon()
            throw e
        } finally {
            session.close()
        }
    }

    /** Método alternativo: ACTION_INSTALL_PACKAGE con content:// (útil en algunos TV Box). */
    fun legacyInstall(act: Activity, file: File) {
        try {
            @Suppress("DEPRECATION")
            val i = Intent(Intent.ACTION_INSTALL_PACKAGE)
                .setDataAndType(ApkProvider.uriFor(file), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            act.startActivity(i)
        } catch (e: Exception) {
            Ui.toast(act, "No se pudo abrir el instalador: ${e.message}")
        }
    }

    internal fun confirmShowing() = main.post {
        if (phase == Phase.COPYING || phase == Phase.CONFIRM) {
            confirmShown = true
            if (phase == Phase.COPYING) setPhase(Phase.CONFIRM)
        }
    }

    /** Resultado final: vuelve a IDLE y avisa. */
    private fun finish(ok: Boolean, msg: String) {
        if (phase == Phase.IDLE) return
        reset()
        listener?.invoke(ok, msg)
    }

    internal fun deliver(ok: Boolean, msg: String) = main.post {
        if (phase == Phase.IDLE) listener?.invoke(ok, msg) // resultado de una instalación anterior: solo se avisa
        else finish(ok, msg)
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                // Instalación que el usuario canceló en Descargol: no le mostramos la ventana de Android.
                if (Installer.wasCancelled(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))) return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(confirm)
                    Installer.confirmShowing()
                } catch (e: Exception) {
                    Installer.deliver(false, "No se pudo mostrar el instalador")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Toast.makeText(ctx, "¡App instalada!", Toast.LENGTH_SHORT).show()
                Installer.deliver(true, "Instalada")
            }
            else -> {
                val msg = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "Instalación cancelada"
                    PackageInstaller.STATUS_FAILURE_BLOCKED -> "Instalación bloqueada por el sistema"
                    PackageInstaller.STATUS_FAILURE_CONFLICT ->
                        "Ya hay una versión instalada con otra firma. Desinstalala primero."
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "La app no es compatible con este equipo"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "El APK está dañado o incompleto"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "No hay espacio suficiente para instalar"
                    else -> "No se pudo instalar"
                }
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                Installer.deliver(false, if (detail.isNullOrBlank() || status == PackageInstaller.STATUS_FAILURE_ABORTED) msg else "$msg\n($detail)")
            }
        }
    }
}
