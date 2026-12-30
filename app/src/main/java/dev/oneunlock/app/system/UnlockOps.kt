package dev.oneunlock.app.system

object UnlockOps {
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private const val TOOLSFV = "/dev/block/by-name/toolsfv"
    private const val PERSISTENT = "/dev/block/by-name/persistent"
    private const val SECONDARY = "/data/local/tmp/oneunlock-toolsfv-orig.bin"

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

    fun backup(backupDir: String): RootShell.Result {
        val dir = shq(backupDir)
        val primary = shq("$backupDir/toolsfv-orig.bin")
        val primaryTmp = shq("$backupDir/toolsfv-orig.bin.tmp")
        val persistent = shq("$backupDir/persistent-orig.bin")
        val persistentTmp = shq("$backupDir/persistent-orig.bin.tmp")
        return RootShell.run(
            "set -e; mkdir -p $dir; SEC=$SECONDARY; " +
                "if [ -f $primary ]; then echo BACKUP_EXISTS_PRIMARY; else dd if=$TOOLSFV of=$primaryTmp bs=4096 2>/dev/null && mv $primaryTmp $primary; fi; " +
                "if [ -f $persistent ]; then echo BACKUP_EXISTS_PERSISTENT; else dd if=$PERSISTENT of=$persistentTmp bs=4096 2>/dev/null && mv $persistentTmp $persistent; fi; " +
                "if [ ! -f \"\$SEC\" ]; then (cp $primary \"\$SEC.tmp\" 2>/dev/null || dd if=$TOOLSFV of=\"\$SEC.tmp\" bs=4096 2>/dev/null) && mv \"\$SEC.tmp\" \"\$SEC\"; fi; " +
                "sync; echo BACKUP_FILES:; ls -l $dir \"\$SEC\"; echo BACKUP_SHAS:; " +
                "sha256sum $primary $persistent \"\$SEC\"; " +
                "LIVE=\$(dd if=$TOOLSFV bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1); " +
                "BK=\$(sha256sum $primary | cut -d' ' -f1); " +
                "TSIZE=\$(blockdev --getsize64 $TOOLSFV 2>/dev/null || echo 0); " +
                "BSIZE=\$(stat -c %s $primary 2>/dev/null || wc -c < $primary); " +
                "echo LIVE_SHA=\$LIVE; echo BACKUP_SHA=\$BK; echo TARGET_SIZE=\$TSIZE; echo BACKUP_SIZE=\$BSIZE; " +
                "if [ \"\$BK\" = \"\$LIVE\" ] && [ \"\$TSIZE\" -gt 0 ] && [ \"\$BSIZE\" = \"\$TSIZE\" ]; then echo BACKUP_VERIFIED=1; else echo BACKUP_VERIFIED=0; fi",
            60
        )
    }

    fun preflight(backupDir: String, payloadPath: String): RootShell.Result {
        val script = """
            D=$TOOLSFV
            PERS=$PERSISTENT
            B=${shq(backupDir)}
            P=${shq(payloadPath)}
            SEC=$SECONDARY
            echo UID=${'$'}(id -u)
            if [ -b "${'$'}D" ]; then echo TARGET_BLOCK=1; else echo TARGET_BLOCK=0; fi
            echo TARGET_SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            REAL=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
            echo TARGET_REAL=${'$'}REAL
            TM=${'$'}(stat -c '%t:%T' "${'$'}REAL" 2>/dev/null || echo x)
            echo TARGET_MAJMIN=${'$'}TM
            DIST=1
            case "${'$'}REAL" in /dev/block/*) ;; *) DIST=0 ;; esac
            if [ "${'$'}TM" = "x" ] || [ "${'$'}TM" = "0:0" ]; then DIST=0; fi
            for N in abl boot system super vendor_boot init_boot persistent devinfo uefi vbmeta_system; do
              R=${'$'}(readlink -f "/dev/block/by-name/${'$'}N" 2>/dev/null || echo "")
              if [ -n "${'$'}R" ] && [ -e "${'$'}R" ]; then
                MM=${'$'}(stat -c '%t:%T' "${'$'}R" 2>/dev/null || echo y)
                if [ "${'$'}MM" = "${'$'}TM" ]; then DIST=0; echo CONFLICT_PART=${'$'}N; fi
              fi
            done
            echo TARGET_DISTINCT=${'$'}DIST
            echo TOOLSFV_SHA=${'$'}(dd if="${'$'}D" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            MISS=""
            for T in dd blockdev sha256sum od sync readlink stat cut tr wc awk df mv head cat ls id; do
              command -v "${'$'}T" >/dev/null 2>&1 || MISS="${'$'}MISS ${'$'}T"
            done
            if [ -z "${'$'}MISS" ]; then echo TOOLS_OK=1; else echo TOOLS_OK=0; fi
            echo TOOLS_MISSING=${'$'}MISS
            FREE=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            [ -n "${'$'}FREE" ] || FREE=${'$'}(df -Pk /data 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            echo DF_FREE_KB=${'$'}{FREE:-0}
            echo BAT_CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            echo BAT_STATUS=${'$'}(cat /sys/class/power_supply/battery/status 2>/dev/null || echo unknown)
            echo BAT_TEMP=${'$'}(cat /sys/class/power_supply/battery/temp 2>/dev/null || echo -1)
            if [ -f "${'$'}B/toolsfv-orig.bin" ]; then
              echo BACKUP_SHA=${'$'}(sha256sum "${'$'}B/toolsfv-orig.bin" | cut -d' ' -f1)
              echo BACKUP_SIZE=${'$'}(stat -c %s "${'$'}B/toolsfv-orig.bin" 2>/dev/null || wc -c < "${'$'}B/toolsfv-orig.bin")
            else
              echo BACKUP_SHA=missing
              echo BACKUP_SIZE=0
            fi
            if [ -f "${'$'}SEC" ]; then
              echo BACKUP2_SHA=${'$'}(sha256sum "${'$'}SEC" | cut -d' ' -f1)
              echo BACKUP2_SIZE=${'$'}(stat -c %s "${'$'}SEC" 2>/dev/null || wc -c < "${'$'}SEC")
            else
              echo BACKUP2_SHA=missing
              echo BACKUP2_SIZE=0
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
        backupDir: String,
        expectedTargetReal: String,
        expectedTargetSize: Long
    ): RootShell.Result {
        if (!Regex("^[0-9a-fA-F]{64}$").matches(expectedSha)) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_BAD_SHA")
        }
        if (payloadBytes <= 0 || payloadBytes > 64L * 1024 * 1024 || payloadBytes % 512L != 0L) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_BAD_SIZE")
        }
        if (!Regex("^/dev/block/[A-Za-z0-9._/-]+$").matches(expectedTargetReal) || expectedTargetReal.contains("..")) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_BAD_TARGET")
        }
        if (expectedTargetSize <= 0 || expectedTargetSize > 64L * 1024 * 1024) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_BAD_TARGET_SIZE")
        }
        val script = """
            D=$TOOLSFV
            PERS=$PERSISTENT
            B=${shq(backupDir)}
            P=${shq(payloadPath)}
            EXPECTED='$expectedSha'
            BYTES=$payloadBytes
            EXPECTED_REAL=${shq(expectedTargetReal)}
            EXPECTED_SIZE=$expectedTargetSize
            SEC=$SECONDARY
            BLOCKS=${'$'}(( (BYTES + 4095) / 4096 ))
            if [ "${'$'}(id -u)" != "0" ]; then echo WRITE_STOPPED_NO_ROOT; exit 2; fi
            if [ ! -b "${'$'}D" ]; then echo WRITE_STOPPED_NOT_BLOCK_DEVICE; exit 2; fi
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            if [ "${'$'}CAP" -ge 0 ] && [ "${'$'}CAP" -lt 25 ]; then echo WRITE_STOPPED_LOW_BATTERY; exit 2; fi
            TEMP=${'$'}(cat /sys/class/power_supply/battery/temp 2>/dev/null || echo -1)
            case "${'$'}TEMP" in ''|*[!0-9-]*) TEMP=-1;; esac
            if [ "${'$'}TEMP" -gt 450 ]; then echo WRITE_STOPPED_HOT_BATTERY; exit 2; fi
            PB=${'$'}(dd if="${'$'}PERS" bs=1 skip=524287 count=1 2>/dev/null | od -An -tx1 | tr -d ' \n')
            if [ "${'$'}PB" != "01" ]; then echo WRITE_STOPPED_OEM_OFF; exit 2; fi
            OTA=${'$'}(ls /data/ota_package 2>/dev/null | wc -l | tr -d ' ')
            if [ "${'$'}OTA" != "0" ]; then echo WRITE_STOPPED_OTA_PENDING; exit 2; fi
            REAL=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
            case "${'$'}REAL" in /dev/block/*) ;; *) echo WRITE_STOPPED_BAD_TARGET; exit 2 ;; esac
            if [ "${'$'}REAL" != "${'$'}EXPECTED_REAL" ]; then echo WRITE_STOPPED_TARGET_CHANGED; exit 2; fi
            TM=${'$'}(stat -c '%t:%T' "${'$'}REAL" 2>/dev/null || echo x)
            if [ "${'$'}TM" = "x" ] || [ "${'$'}TM" = "0:0" ]; then echo WRITE_STOPPED_BAD_TARGET; exit 2; fi
            for N in abl boot system super vendor_boot init_boot persistent devinfo uefi vbmeta_system; do
              R=${'$'}(readlink -f "/dev/block/by-name/${'$'}N" 2>/dev/null || echo "")
              if [ -n "${'$'}R" ] && [ -e "${'$'}R" ]; then
                MM=${'$'}(stat -c '%t:%T' "${'$'}R" 2>/dev/null || echo y)
                if [ "${'$'}MM" = "${'$'}TM" ]; then echo WRITE_STOPPED_TARGET_CONFLICT; exit 2; fi
              fi
            done
            SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            echo TARGET_SIZE=${'$'}SIZE
            if [ "${'$'}SIZE" != "${'$'}EXPECTED_SIZE" ]; then echo WRITE_STOPPED_TARGET_SIZE_CHANGED; exit 2; fi
            if [ "${'$'}SIZE" -lt "${'$'}BYTES" ]; then echo WRITE_STOPPED_PARTITION_TOO_SMALL; exit 2; fi
            if [ ! -f "${'$'}P" ]; then echo WRITE_STOPPED_NO_PAYLOAD; exit 2; fi
            PSIZE=${'$'}(stat -c %s "${'$'}P" 2>/dev/null || wc -c < "${'$'}P")
            if [ "${'$'}PSIZE" != "${'$'}BYTES" ]; then echo WRITE_STOPPED_PAYLOAD_SIZE_CHANGED; exit 2; fi
            PSHA=${'$'}(sha256sum "${'$'}P" | cut -d' ' -f1)
            echo PAYLOAD_SHA=${'$'}PSHA
            if [ "${'$'}PSHA" != "${'$'}EXPECTED" ]; then echo WRITE_STOPPED_PAYLOAD_CHANGED; exit 2; fi
            CUR=${'$'}(dd if="${'$'}D" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            CURPRE=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}BLOCKS 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            echo CURRENT_SHA=${'$'}CUR
            echo CURRENT_PREFIX_SHA=${'$'}CURPRE
            if [ "${'$'}CURPRE" = "${'$'}EXPECTED" ]; then echo WRITE_NOT_NEEDED; exit 0; fi
            BK=""
            ORIG=""
            for C in "${'$'}B/toolsfv-orig.bin" "${'$'}SEC"; do
              if [ -f "${'$'}C" ]; then
                S=${'$'}(sha256sum "${'$'}C" | cut -d' ' -f1)
                if [ "${'$'}S" = "${'$'}CUR" ]; then BK="${'$'}C"; ORIG="${'$'}S"; break; fi
              fi
            done
            if [ -z "${'$'}BK" ]; then echo WRITE_STOPPED_BACKUP_STALE; exit 2; fi
            echo BACKUP_SHA=${'$'}ORIG
            echo BACKUP_FILE=${'$'}BK
            TAIL_BEFORE=${'$'}(dd if="${'$'}D" bs=512 skip=${'$'}(( BYTES / 512 )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            echo TAIL_BEFORE=${'$'}TAIL_BEFORE
            svc power stayon true >/dev/null 2>&1
            sync
            echo WRITE_BEGUN
            dd if="${'$'}P" of="${'$'}D" bs=4096 count=${'$'}BLOCKS conv=notrunc,fsync 2>&1
            RC=${'$'}?
            sync
            echo DD_RC=${'$'}RC
            RB=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}BLOCKS 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            TAIL_AFTER=${'$'}(dd if="${'$'}D" bs=512 skip=${'$'}(( BYTES / 512 )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            echo READBACK_SHA=${'$'}RB
            echo TAIL_AFTER=${'$'}TAIL_AFTER
            if [ "${'$'}RC" = "0" ] && [ "${'$'}RB" = "${'$'}EXPECTED" ] && [ "${'$'}TAIL_BEFORE" = "${'$'}TAIL_AFTER" ]; then
              echo WRITE_GOOD
            else
              echo WRITE_DIFFERS
              dd if="${'$'}BK" of="${'$'}D" bs=4096 conv=notrunc,fsync 2>&1
              RRC=${'$'}?
              sync
              BYTES_ORIG=${'$'}(stat -c %s "${'$'}BK" 2>/dev/null || wc -c < "${'$'}BK")
              REST=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES_ORIG + 4095) / 4096 )) 2>/dev/null | head -c "${'$'}BYTES_ORIG" | sha256sum | cut -d' ' -f1)
              echo RESTORE_DD_RC=${'$'}RRC
              echo RESTORE_SHA=${'$'}REST
              if [ "${'$'}RRC" = "0" ] && [ "${'$'}REST" = "${'$'}ORIG" ]; then echo RESTORED; else echo RESTORE_FAILED; fi
            fi
            svc power stayon false >/dev/null 2>&1
        """.trimIndent()
        return RootShell.run(script, 180)
    }

    fun reboot(): RootShell.Result = RootShell.run("sync; (svc power reboot || reboot) 2>/dev/null", 20)

    fun restore(backupDir: String): RootShell.Result {
        val script = """
            D=$TOOLSFV
            B=${shq(backupDir)}
            SEC=$SECONDARY
            BK=""
            if [ -f "${'$'}B/toolsfv-orig.bin" ]; then BK="${'$'}B/toolsfv-orig.bin"; elif [ -f "${'$'}SEC" ]; then BK="${'$'}SEC"; fi
            if [ -z "${'$'}BK" ]; then echo NO_BACKUP; exit 1; fi
            if [ ! -b "${'$'}D" ]; then echo RESTORE_FAILED_NOT_BLOCK; exit 2; fi
            REAL=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
            case "${'$'}REAL" in /dev/block/*) ;; *) echo RESTORE_FAILED_BAD_TARGET; exit 2 ;; esac
            TM=${'$'}(stat -c '%t:%T' "${'$'}REAL" 2>/dev/null || echo x)
            if [ "${'$'}TM" = "x" ] || [ "${'$'}TM" = "0:0" ]; then echo RESTORE_FAILED_BAD_TARGET; exit 2; fi
            for N in abl boot system super vendor_boot init_boot persistent devinfo uefi vbmeta_system; do
              R=${'$'}(readlink -f "/dev/block/by-name/${'$'}N" 2>/dev/null || echo "")
              if [ -n "${'$'}R" ] && [ -e "${'$'}R" ]; then
                MM=${'$'}(stat -c '%t:%T' "${'$'}R" 2>/dev/null || echo y)
                if [ "${'$'}MM" = "${'$'}TM" ]; then echo RESTORE_FAILED_TARGET_CONFLICT; exit 2; fi
              fi
            done
            ORIG=${'$'}(sha256sum "${'$'}BK" | cut -d' ' -f1)
            SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            BYTES=${'$'}(stat -c %s "${'$'}BK" 2>/dev/null || wc -c < "${'$'}BK")
            if [ "${'$'}SIZE" -le 0 ] || [ "${'$'}BYTES" -le 0 ] || [ "${'$'}BYTES" != "${'$'}SIZE" ]; then echo RESTORE_FAILED_BACKUP_SIZE; exit 2; fi
            echo BACKUP_FILE=${'$'}BK
            echo TARGET_SIZE=${'$'}SIZE
            dd if="${'$'}BK" of="${'$'}D" bs=4096 conv=notrunc,fsync 2>&1
            RC=${'$'}?
            sync
            REST=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES + 4095) / 4096 )) 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            echo DD_RC=${'$'}RC
            echo RESTORE_SHA=${'$'}REST
            echo ORIG_SHA=${'$'}ORIG
            if [ "${'$'}RC" = "0" ] && [ "${'$'}REST" = "${'$'}ORIG" ]; then echo RESTORE_GOOD; else echo RESTORE_FAILED; fi
        """.trimIndent()
        return RootShell.run(script, 120)
    }
}
