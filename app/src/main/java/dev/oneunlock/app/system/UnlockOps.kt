package dev.oneunlock.app.system

object UnlockOps {
    private const val TOOLSFV = "/dev/block/by-name/toolsfv"
    private const val PERSISTENT = "/dev/block/by-name/persistent"

    fun enableOemProps(): RootShell.Result = RootShell.run(
        "resetprop ro.boot.other.locked 0; resetprop -n ro.oem_unlock_supported 1; " +
            "echo other_locked=\$(getprop ro.boot.other.locked); " +
            "echo oem_unlock_supported=\$(getprop ro.oem_unlock_supported)",
        20
    )

    fun oemState(): RootShell.Result = RootShell.run(
        "B=\$(dd if=$PERSISTENT bs=1 skip=524287 count=1 2>/dev/null | od -An -tx1 | tr -d ' \\n'); " +
            "echo PERSISTENT_BYTE=\$B; " +
            "cmd persistent_data_block status 2>&1 | head -6",
        20
    )

    fun backup(backupDir: String): RootShell.Result = RootShell.run(
        "set -e; mkdir -p '$backupDir'; " +
            "dd if=$TOOLSFV of='$backupDir/toolsfv-orig.bin' bs=4096 2>/dev/null; " +
            "dd if=$PERSISTENT of='$backupDir/persistent-orig.bin' bs=4096 2>/dev/null; " +
            "sync; echo BACKUP_FILES:; ls -l '$backupDir'; echo BACKUP_SHAS:; " +
            "sha256sum '$backupDir/toolsfv-orig.bin' '$backupDir/persistent-orig.bin'",
        60
    )

    fun preflight(backupDir: String, payloadPath: String): RootShell.Result {
        val script = """
            D=$TOOLSFV
            PERS=$PERSISTENT
            B='$backupDir'
            P='$payloadPath'
            echo UID=${'$'}(id -u)
            if [ -b "${'$'}D" ]; then echo TARGET_BLOCK=1; else echo TARGET_BLOCK=0; fi
            echo TARGET_SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            echo TOOLSFV_SHA=${'$'}(dd if="${'$'}D" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            if [ -f "${'$'}B/toolsfv-orig.bin" ]; then
              echo BACKUP_SHA=${'$'}(sha256sum "${'$'}B/toolsfv-orig.bin" | cut -d' ' -f1)
              echo BACKUP_SIZE=${'$'}(stat -c %s "${'$'}B/toolsfv-orig.bin" 2>/dev/null || wc -c < "${'$'}B/toolsfv-orig.bin")
            else
              echo BACKUP_SHA=missing
              echo BACKUP_SIZE=0
            fi
            echo PERSISTENT_BYTE=${'$'}(dd if="${'$'}PERS" bs=1 skip=524287 count=1 2>/dev/null | od -An -tx1 | tr -d ' \n')
            echo PDB=${'$'}(cmd persistent_data_block status 2>&1 | tr '\n' ';' | head -c 240)
            echo OTA_COUNT=${'$'}(ls /data/ota_package 2>/dev/null | wc -l | tr -d ' ')
            if [ -f "${'$'}P" ]; then
              echo PAYLOAD_SHA=${'$'}(sha256sum "${'$'}P" | cut -d' ' -f1)
              echo PAYLOAD_SIZE=${'$'}(stat -c %s "${'$'}P" 2>/dev/null || wc -c < "${'$'}P")
            else
              echo PAYLOAD_SHA=missing
              echo PAYLOAD_SIZE=0
            fi
        """.trimIndent()
        return RootShell.run(script, 45)
    }

    fun write(
        payloadPath: String,
        expectedSha: String,
        payloadBytes: Long,
        backupDir: String
    ): RootShell.Result {
        val script = """
            D=$TOOLSFV
            B='$backupDir'
            P='$payloadPath'
            EXPECTED='$expectedSha'
            BYTES=$payloadBytes
            BLOCKS=${'$'}(( (BYTES + 4095) / 4096 ))
            if [ "${'$'}(id -u)" != "0" ]; then echo WRITE_STOPPED_NO_ROOT; exit 2; fi
            if [ ! -b "${'$'}D" ]; then echo WRITE_STOPPED_NOT_BLOCK_DEVICE; exit 2; fi
            SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            echo TARGET_SIZE=${'$'}SIZE
            if [ "${'$'}SIZE" -lt "${'$'}BYTES" ]; then echo WRITE_STOPPED_PARTITION_TOO_SMALL; exit 2; fi
            if [ ! -f "${'$'}P" ]; then echo WRITE_STOPPED_NO_PAYLOAD; exit 2; fi
            PSHA=${'$'}(sha256sum "${'$'}P" | cut -d' ' -f1)
            echo PAYLOAD_SHA=${'$'}PSHA
            if [ "${'$'}PSHA" != "${'$'}EXPECTED" ]; then echo WRITE_STOPPED_PAYLOAD_CHANGED; exit 2; fi
            if [ ! -f "${'$'}B/toolsfv-orig.bin" ]; then echo WRITE_STOPPED_NO_BACKUP; exit 2; fi
            ORIG=${'$'}(sha256sum "${'$'}B/toolsfv-orig.bin" | cut -d' ' -f1)
            CUR=${'$'}(dd if="${'$'}D" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            CURPRE=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}BLOCKS 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            echo BACKUP_SHA=${'$'}ORIG
            echo CURRENT_SHA=${'$'}CUR
            echo CURRENT_PREFIX_SHA=${'$'}CURPRE
            if [ "${'$'}CURPRE" = "${'$'}EXPECTED" ]; then echo WRITE_NOT_NEEDED; exit 0; fi
            if [ "${'$'}CUR" != "${'$'}ORIG" ]; then echo WRITE_STOPPED_BACKUP_STALE; exit 2; fi
            TAIL_BEFORE=${'$'}(dd if="${'$'}D" bs=4096 skip=${'$'}BLOCKS 2>/dev/null | sha256sum | cut -d' ' -f1)
            echo TAIL_BEFORE=${'$'}TAIL_BEFORE
            echo WRITE_BEGUN
            dd if="${'$'}P" of="${'$'}D" bs=4096 count=${'$'}BLOCKS conv=notrunc,fsync 2>&1
            RC=${'$'}?
            sync
            echo DD_RC=${'$'}RC
            RB=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}BLOCKS 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            TAIL_AFTER=${'$'}(dd if="${'$'}D" bs=4096 skip=${'$'}BLOCKS 2>/dev/null | sha256sum | cut -d' ' -f1)
            echo READBACK_SHA=${'$'}RB
            echo TAIL_AFTER=${'$'}TAIL_AFTER
            if [ "${'$'}RC" = "0" ] && [ "${'$'}RB" = "${'$'}EXPECTED" ] && [ "${'$'}TAIL_BEFORE" = "${'$'}TAIL_AFTER" ]; then
              echo WRITE_GOOD
            else
              echo WRITE_DIFFERS
              dd if="${'$'}B/toolsfv-orig.bin" of="${'$'}D" bs=4096 conv=fsync 2>&1
              RRC=${'$'}?
              sync
              BYTES_ORIG=${'$'}(stat -c %s "${'$'}B/toolsfv-orig.bin" 2>/dev/null || wc -c < "${'$'}B/toolsfv-orig.bin")
              REST=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES_ORIG + 4095) / 4096 )) 2>/dev/null | sha256sum | cut -d' ' -f1)
              echo RESTORE_DD_RC=${'$'}RRC
              echo RESTORE_SHA=${'$'}REST
              if [ "${'$'}RRC" = "0" ] && [ "${'$'}REST" = "${'$'}ORIG" ]; then echo RESTORED; else echo RESTORE_FAILED; fi
            fi
        """.trimIndent()
        return RootShell.run(script, 180)
    }

    fun restore(backupDir: String): RootShell.Result {
        val script = """
            D=$TOOLSFV
            B='$backupDir'
            if [ ! -f "${'$'}B/toolsfv-orig.bin" ]; then echo NO_BACKUP; exit 1; fi
            if [ ! -b "${'$'}D" ]; then echo RESTORE_FAILED_NOT_BLOCK; exit 2; fi
            ORIG=${'$'}(sha256sum "${'$'}B/toolsfv-orig.bin" | cut -d' ' -f1)
            dd if="${'$'}B/toolsfv-orig.bin" of="${'$'}D" bs=4096 conv=fsync 2>&1
            RC=${'$'}?
            sync
            BYTES=${'$'}(stat -c %s "${'$'}B/toolsfv-orig.bin" 2>/dev/null || wc -c < "${'$'}B/toolsfv-orig.bin")
            REST=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES + 4095) / 4096 )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            echo DD_RC=${'$'}RC
            echo RESTORE_SHA=${'$'}REST
            echo ORIG_SHA=${'$'}ORIG
            if [ "${'$'}RC" = "0" ] && [ "${'$'}REST" = "${'$'}ORIG" ]; then echo RESTORE_GOOD; else echo RESTORE_FAILED; fi
        """.trimIndent()
        return RootShell.run(script, 120)
    }
}
