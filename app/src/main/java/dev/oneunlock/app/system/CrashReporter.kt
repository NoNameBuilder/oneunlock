package dev.oneunlock.app.system

import android.app.Application
import android.content.Context
import android.os.Build
import dev.oneunlock.app.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CrashReporter {
    private const val FILE_NAME = "last_crash.txt"

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date())
                val device = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
                val text = format(throwable, thread.name, BuildConfig.VERSION_NAME, device, stamp)
                file(app).writeText(text.take(256 * 1024))
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }

    internal fun format(
        throwable: Throwable,
        threadName: String,
        appVersion: String,
        device: String,
        time: String
    ): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return buildString {
            appendLine("OneUnlock crash log")
            appendLine("Time: $time")
            appendLine("App: $appVersion")
            appendLine("Device: $device")
            appendLine("Thread: $threadName")
            appendLine()
            append(sw.toString())
        }
    }

    fun read(context: Context): String? {
        val f = file(context)
        if (!f.isFile) return null
        return try {
            f.readText().takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    fun clear(context: Context) {
        try {
            file(context).delete()
        } catch (_: Exception) {
        }
    }
}
