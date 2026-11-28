package com.maliboost.app

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saves crashes and pipeline errors to a file the app can show, so users can report them. */
object CrashLog {
    private var file: File? = null

    fun install(ctx: Context) {
        file = File(ctx.filesDir, "last_error.txt")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            record(e, fatal = true, where = "thread ${thread.name}")
            previous?.uncaughtException(thread, e)
        }
    }

    fun record(t: Throwable, fatal: Boolean, where: String) {
        val f = file ?: return
        runCatching {
            val sw = StringWriter()
            t.printStackTrace(PrintWriter(sw))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.UK).format(Date())
            f.writeText(
                "${if (fatal) "CRASH" else "ERROR"} in $where at $time\n" +
                    "MaliBoost ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n" +
                    "GPU: ${Gpu.info?.renderer ?: "?"}\n\n" + sw.toString().take(6000)
            )
        }
    }

    fun read(): String? = file?.takeIf { it.exists() }?.readText()
    fun clear() { file?.delete() }
}

class MaliBoostApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        Settings.init(this)
    }
}
