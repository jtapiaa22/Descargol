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
import android.provider.Settings
import android.widget.Toast
import java.io.File

/**
 * Instalación de APKs sin AndroidX: usa PackageInstaller (sesiones) y, si falla,
 * el intent clásico con un ContentProvider propio.
 */
object Installer {
    /** Se llama en el hilo principal con el resultado de la última instalación. */
    var listener: ((ok: Boolean, msg: String) -> Unit)? = null

    private var pending: File? = null
    private val main = Handler(Looper.getMainLooper())

    fun install(act: Activity, file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !act.packageManager.canRequestPackageInstalls()) {
            pending = file
            AlertDialog.Builder(act)
                .setTitle("Permitir instalaciones")
                .setMessage("Para instalar apps, Android necesita que habilites \"Instalar apps desconocidas\" " +
                    "para Descargol. Se abrirá la configuración: activalo y volvé con Atrás.")
                .setPositiveButton("Abrir configuración") { _, _ -> openUnknownSources(act) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        Ui.toast(act, "Preparando instalación…")
        val app = act.applicationContext
        Thread {
            try {
                sessionInstall(app, file)
            } catch (e: Exception) {
                main.post { legacyInstall(act, file) }
            }
        }.start()
    }

    /** Llamar en onResume: si veníamos de habilitar el permiso, reintenta. */
    fun resumePending(act: Activity) {
        val f = pending ?: return
        if (Build.VERSION.SDK_INT >= 26 && act.packageManager.canRequestPackageInstalls()) {
            pending = null
            install(act, f)
        }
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

    private fun sessionInstall(ctx: Context, file: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setSize(file.length())
        val id = pi.createSession(params)
        val session = pi.openSession(id)
        try {
            session.openWrite("base.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out, 256 * 1024) }
                session.fsync(out)
            }
            val intent = Intent(ctx, InstallReceiver::class.java).putExtra("path", file.absolutePath)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
            val p = PendingIntent.getBroadcast(ctx, id, intent, flags)
            session.commit(p.intentSender)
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

    internal fun deliver(ok: Boolean, msg: String) = main.post { listener?.invoke(ok, msg) }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(confirm)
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
