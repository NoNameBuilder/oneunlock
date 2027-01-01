package dev.oneunlock.app.system

import org.junit.Assert.assertEquals
import org.junit.Test

class UnlockOpsTest {
    private val sha = "a".repeat(64)

    @Test
    fun parsesToolsBackupShaInsteadOfPersistentBackupSha() {
        val tools = "c".repeat(64)
        val persistent = "b".repeat(64)
        val out = """
            PERSISTENT_PATH=/dev/block/by-name/persistent
            PERSISTENT_LIVE_SHA=$persistent
            PERSISTENT_BACKUP_SHA=$persistent
            PERSISTENT_VERIFIED=1
            BACKUP_SHA=$tools
            BACKUP_VERIFIED=1
        """.trimIndent()
        assertEquals(tools, UnlockOps.parseBackupSha(out))
    }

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
