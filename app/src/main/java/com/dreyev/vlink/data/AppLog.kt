package com.dreyev.vlink.data

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small diagnostic log for problems we can't see from here, such as the Android Auto screen
 * staying empty. Events go to one file per day (vlink-app-yyyyMMdd.txt, shared by "Send logs");
 * a crash is also written to its own file and copied to Downloads/dreyev-vlink right away.
 */
object AppLog {
    private var appContext: Context? = null

    fun install(context: Context) {
        appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try { crash(thread.name, e) } catch (_: Throwable) {}
            previous?.uncaughtException(thread, e)
        }
    }

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "logs").apply { mkdirs() }

    /** Today's event log, if one exists. */
    fun latest(context: Context): File? = dir(context).listFiles { f -> f.name.startsWith("vlink-app-") }?.maxByOrNull { it.lastModified() }

    fun event(msg: String) {
        Log.i("VLink", msg)
        val ctx = appContext ?: return
        try {
            val now = Date()
            File(dir(ctx), "vlink-app-" + SimpleDateFormat("yyyyMMdd", Locale.US).format(now) + ".txt")
                .appendText(SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(now) + " " + msg + "\n")
        } catch (_: Exception) {}
    }

    fun error(msg: String, e: Throwable) {
        Log.w("VLink", msg, e)
        event("ERROR $msg: " + stack(e))
    }

    private fun crash(thread: String, e: Throwable) {
        val ctx = appContext ?: return
        val text = "CRASH on thread $thread\n" + stack(e)
        event(text)
        val f = File(dir(ctx), "vlink-crash-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt")
        f.writeText(text)
        Downloads.save(ctx, f, "text/plain")
    }

    private fun stack(e: Throwable): String = StringWriter().also { e.printStackTrace(PrintWriter(it)) }.toString()
}
