package dev.oneunlock.app

import dev.oneunlock.app.system.CrashReporter
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashReporterTest {
    @Test
    fun formatsCrashLogWithStackTrace() {
        val ex = IllegalStateException("boom")
        val s = CrashReporter.format(ex, "main", "1.1.0", "samsung SM-S928B, Android 16", "2026-12-30 20:00:00 +0200")
        assertTrue(s.contains("OneUnlock crash log"))
        assertTrue(s.contains("App: 1.1.0"))
        assertTrue(s.contains("Device: samsung SM-S928B, Android 16"))
        assertTrue(s.contains("Thread: main"))
        assertTrue(s.contains("IllegalStateException: boom"))
    }
}
