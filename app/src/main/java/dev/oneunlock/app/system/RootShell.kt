package dev.oneunlock.app.system

import android.annotation.SuppressLint
import android.os.Build
import java.util.concurrent.TimeUnit

object RootShell {
    @SuppressLint("NewApi")
    internal fun waitForCompat(
        process: Process,
        timeoutSec: Long,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean {
        if (sdkInt >= Build.VERSION_CODES.O) {
            return process.waitFor(timeoutSec, TimeUnit.SECONDS)
        }
        val deadline = System.currentTimeMillis() + timeoutSec * 1000L
        while (System.currentTimeMillis() < deadline) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                Thread.sleep(50)
            }
        }
        return false
    }

    data class Result(
        val ok: Boolean,
        val exit: Int,
        val output: String,
        val timedOut: Boolean = false
    )

    private fun drain(process: Process): Pair<StringBuilder, Thread> {
        val out = StringBuilder()
        val thread = Thread {
            try {
                process.inputStream.bufferedReader().use { reader ->
                    reader.forEachLine { line -> out.appendLine(line) }
                }
            } catch (_: Exception) {
            }
        }
        thread.isDaemon = true
        thread.start()
        return out to thread
    }

    fun run(cmd: String, timeoutSec: Long = 30): Result {
        return try {
            val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val (out, drain) = drain(process)
            val finished = waitForCompat(process, timeoutSec)
            if (!finished) {
                process.destroy()
                drain.join(1500)
                return Result(false, -1, out.toString() + "\n[timed out after ${timeoutSec}s]", timedOut = true)
            }
            drain.join(2000)
            val code = process.exitValue()
            Result(code == 0, code, out.toString())
        } catch (e: Exception) {
            Result(false, -1, "su failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun isRootAvailable(): Boolean {
        val r = run("id", 25)
        return r.output.contains("uid=0")
    }

    fun runShell(cmd: String, timeoutSec: Long = 10): Result {
        return try {
            val process = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val (out, drain) = drain(process)
            val finished = waitForCompat(process, timeoutSec)
            if (!finished) {
                process.destroy()
                drain.join(1000)
                return Result(false, -1, out.toString() + "\n[timed out]", timedOut = true)
            }
            drain.join(2000)
            val code = process.exitValue()
            Result(code == 0, code, out.toString())
        } catch (e: Exception) {
            Result(false, -1, "sh failed: ${e.message}")
        }
    }
}
