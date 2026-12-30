package dev.oneunlock.app.system

import android.os.Build
import java.util.concurrent.TimeUnit

object RootShell {
    private fun waitForCompat(process: Process, timeoutSec: Long): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return waitForCompat(process, timeoutSec)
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

    fun run(cmd: String, timeoutSec: Long = 30): Result {
        return try {
            val process = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = StringBuilder()
            val drain = Thread {
                try {
                    process.inputStream.bufferedReader().use { reader ->
                        reader.forEachLine { line -> out.appendLine(line) }
                    }
                } catch (_: Exception) {
                }
            }
            drain.isDaemon = true
            drain.start()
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
            val out = process.inputStream.bufferedReader().readText()
            val finished = waitForCompat(process, timeoutSec)
            if (!finished) {
                process.destroy()
                return Result(false, -1, out + "\n[timed out]")
            }
            Result(process.exitValue() == 0, process.exitValue(), out)
        } catch (e: Exception) {
            Result(false, -1, "sh failed: ${e.message}")
        }
    }
}
