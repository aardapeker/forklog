package com.aardapeker.forklog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Updates of Forklog itself, streamed from the PC into a PackageInstaller session.
 * The session is locked to this app's package name, so the PC can never install any other app,
 * and Android still checks that the update is signed with the same key.
 */
class Installer(private val context: Context) {
    private class Update(val session: PackageInstaller.Session, val out: OutputStream, val size: Long) {
        var written = 0L
    }

    private val open = ConcurrentHashMap<Int, Update>()
    private val installer get() = context.packageManager.packageInstaller

    fun begin(id: Int, size: Long) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            throw ForklogError("needs_permission", "On the phone, open Forklog and tap \"Allow updates from the PC\" first")
        }
        if (size <= 0 || size > MAX_SIZE) throw ForklogError("too_big", "That isn't a Forklog APK")
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName) // only Forklog, nothing else
            setSize(size)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val session = installer.openSession(installer.createSession(params))
        open[id] = Update(session, session.openWrite("forklog.apk", 0, size), size)
    }

    /** False when the id isn't an update (the chunk belongs to something else). */
    fun write(id: Int, data: ByteArray): Boolean {
        val up = open[id] ?: return false
        if (up.written + data.size > up.size) { abort(id); throw ForklogError("bad_request", "More data than announced") }
        try { up.out.write(data) } catch (e: Exception) { abort(id); throw ForklogError("io", "Couldn't write the update") }
        up.written += data.size
        return true
    }

    /** Hands the APK to Android; the result arrives in [InstallReceiver]. */
    fun finish(id: Int) {
        val up = open.remove(id) ?: throw ForklogError("not_found", "No such update")
        try {
            up.session.fsync(up.out)
            up.out.close()
            if (up.written != up.size) throw ForklogError("io", "Update incomplete")
            val status = PendingIntent.getBroadcast(
                context, id, Intent(context, InstallReceiver::class.java),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, // the installer fills in the result
            )
            up.session.commit(status.intentSender)
            up.session.close()
        } catch (e: Exception) {
            try { up.session.abandon() } catch (_: Exception) {}
            throw e as? ForklogError ?: ForklogError("io", "Couldn't hand the update to Android")
        }
    }

    fun abort(id: Int) {
        val up = open.remove(id) ?: return
        try { up.out.close() } catch (_: Exception) {}
        try { up.session.abandon() } catch (_: Exception) {}
    }

    fun abortAll() = open.keys.toList().forEach(::abort)

    companion object {
        const val MAX_SIZE = 200L * 1024 * 1024
        const val CHANNEL = "updates"
    }
}

/** The installer's answer: ask the user to confirm, or tell them it failed. Success replaces this app. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                // Android may not let a background app open the dialog, so a notification can open it too
                try { context.startActivity(confirm) } catch (_: Exception) {}
                notify(context, "Forklog update ready", "Tap to install the new version", PendingIntent.getActivity(context, 0, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> notify(
                context, "Forklog update failed",
                intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Android didn't install it",
                PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
        }
    }

    private fun notify(context: Context, title: String, text: String, tap: PendingIntent) {
        val nm = context.getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(NotificationChannel(Installer.CHANNEL, "Updates from the PC", NotificationManager.IMPORTANCE_HIGH))
        nm.notify(
            2,
            Notification.Builder(context, Installer.CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_forklog)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build(),
        )
    }
}
