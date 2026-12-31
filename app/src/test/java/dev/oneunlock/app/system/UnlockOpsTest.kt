package dev.oneunlock.app.system

import org.junit.Assert.assertEquals
import org.junit.Test

class UnlockOpsTest {
    private val sha = "a".repeat(64)

    @Test
    fun rejectsInvalidWriteArgumentsBeforeRunningShell() {
        assertEquals(
            "WRITE_STOPPED_BAD_SHA",
            UnlockOps.write("/tmp/p", "bad", 512, "/tmp", "/dev/block/sda1", 2097152, sha).output
        )
        assertEquals(
            "WRITE_STOPPED_BAD_BACKUP_HASH",
            UnlockOps.write("/tmp/p", sha, 512, "/tmp", "/dev/block/sda1", 2097152, "bad").output
        )
        assertEquals(
            "WRITE_STOPPED_BAD_SIZE",
            UnlockOps.write("/tmp/p", sha, 513, "/tmp", "/dev/block/sda1", 2097152, sha).output
        )
        assertEquals(
            "WRITE_STOPPED_BAD_TARGET",
            UnlockOps.write("/tmp/p", sha, 512, "/tmp", "/dev/block/../sda1", 2097152, sha).output
        )
        assertEquals(
            "WRITE_STOPPED_BAD_TARGET_SIZE",
            UnlockOps.write("/tmp/p", sha, 512, "/tmp", "/dev/block/sda1", 0, sha).output
        )
        assertEquals(
            "WRITE_STOPPED_PARTITION_TOO_SMALL",
            UnlockOps.write("/tmp/p", sha, 1024, "/tmp", "/dev/block/sda1", 512, sha).output
        )
    }
}
