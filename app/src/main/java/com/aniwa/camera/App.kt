package com.aniwa.camera

import android.app.Application
import android.content.Context
import java.io.File

/** Keeps a note of the last crash on the phone, shown in the camera checker. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { crashFile(this).writeText(e.stackTraceToString().take(3000)) }
            old?.uncaughtException(t, e)
        }
    }
    companion object {
        fun crashFile(c: Context) = File(c.filesDir, "last-crash.txt")
    }
}
