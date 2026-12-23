package com.example.autoappchartoverlay

import android.content.Context
import java.io.File
import java.util.Date

/** Keeps the latest errors on the phone so they can be shared and fixed. */
object ErrorLog {
    private fun file(context: Context) = File(context.filesDir, "errors.txt")

    fun add(context: Context, where: String, error: Throwable) {
        runCatching {
            val entry = "${Date()} build ${BuildConfig.VERSION_CODE} $where\n" +
                error.stackTraceToString().take(1500) + "\n"
            file(context).writeText((read(context) + entry).takeLast(8000))
        }
    }

    fun read(context: Context): String = runCatching { file(context).readText() }.getOrDefault("")

    /** Records crashes too, then lets Android handle them as usual. */
    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(app, previous))
    }

    private class Handler(
        val context: Context, val previous: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            add(context, "crash", error)
            previous?.uncaughtException(thread, error)
        }
    }
}
