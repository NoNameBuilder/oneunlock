package dev.oneunlock.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootShellTest {
    @Test
    fun waitForCompatUsesTimedWaitOnApi26Plus() {
        val p = ProcessBuilder("sh", "-c", "exit 0").start()
        assertTrue(RootShell.waitForCompat(p, 5, 30))
    }

    @Test
    fun waitForCompatTimesOutOnApi26Plus() {
        val p = ProcessBuilder("sh", "-c", "sleep 5").start()
        try {
            assertFalse(RootShell.waitForCompat(p, 1, 30))
        } finally {
            p.destroyForcibly()
        }
    }

    @Test
    fun waitForCompatPollsOnApi24() {
        val p = ProcessBuilder("sh", "-c", "exit 0").start()
        assertTrue(RootShell.waitForCompat(p, 5, 24))
    }

    @Test
    fun runShellReadsOutput() {
        val r = RootShell.runShell("printf oneunlock")
        assertTrue(r.ok)
        assertEquals("oneunlock", r.output.trim())
    }
}
