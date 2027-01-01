package dev.oneunlock.app.system

object UnlockOps {
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private val TOOLSFV_RESOLVE = """
        D=/dev/block/by-name/toolsfv
        for C in /dev/block/by-name/toolsfv /dev/block/bootdevice/by-name/toolsfv /dev/block/platform/*/*/by-name/toolsfv /dev/block/platform/*/by-name/toolsfv; do
          [ -b "${'$'}C" ] || continue
          D="${'$'}C"; break
        done
    """.trimIndent()
    private val PDB_RESOLVE = """
        PERS=""
        for C in "${'$'}(getprop ro.frp.pst 2>/dev/null | tr -d '\r')" /dev/block/bootdevice/by-name/frp /dev/block/by-name/frp /dev/block/platform/*/*/by-name/frp /dev/block/platform/*/by-name/frp /dev/block/bootdevice/by-name/persistent /dev/block/by-name/persistent /dev/block/platform/*/*/by-name/persistent /dev/block/platform/*/by-name/persistent /dev/block/persistent; do
          [ -n "${'$'}C" ] || continue
          if [ -b "${'$'}C" ]; then PERS="${'$'}C"; break; fi
        done
    """.trimIndent()
    private const val SECONDARY = "/data/local/tmp/oneunlock-toolsfv-orig.bin"

    fun enableOemProps(): RootShell.Result = RootShell.run(
        "resetprop ro.boot.other.locked 0; resetprop -n ro.oem_unlock_supported 1; " +
            "echo other_locked=\$(getprop ro.boot.other.locked); " +
            "echo oem_unlock_supported=\$(getprop ro.oem_unlock_supported)",
        20
    )

    fun oemState(): RootShell.Result = RootShell.run(
        """
            $PDB_RESOLVE
            if [ -n "${'$'}PERS" ]; then B=${'$'}(tail -c 1 "${'$'}PERS" 2>/dev/null | od -An -tx1 | tr -d ' \n'); else B=""; fi
            echo PERSISTENT_PATH=${'$'}PERS
            echo PERSISTENT_BYTE=${'$'}B
            cmd persistent_data_block status 2>&1 | head -6
        """.trimIndent(),
        20
    )

    fun backup(backupDir: String): RootShell.Result {
        val dir = shq(backupDir)
        val primary = shq("$backupDir/toolsfv-orig.bin")
        val primaryTmp = shq("$backupDir/toolsfv-orig.bin.tmp")
        val persistent = shq("$backupDir/persistent-orig.bin")
        val persistentTmp = shq("$backupDir/persistent-orig.bin.tmp")
        val script = """
            $TOOLSFV_RESOLVE
            $PDB_RESOLVE
            B=$dir
            SEC=$SECONDARY
            if [ ! -b "${'$'}D" ]; then echo BACKUP_FAILED_NOT_BLOCK; exit 2; fi
            if [ -z "${'$'}PERS" ] || [ ! -b "${'$'}PERS" ]; then echo BACKUP_FAILED_PERSISTENT_MISSING; exit 2; fi
            REAL=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
            case "${'$'}REAL" in /dev/block/*) ;; *) echo BACKUP_FAILED_BAD_TARGET; exit 2 ;; esac
            PDEV=${'$'}{REAL##*/}
            PNAME=${'$'}(awk -F= '${'$'}1=="PARTNAME"{print ${'$'}2; exit}' "/sys/class/block/${'$'}PDEV/uevent" 2>/dev/null)
            if [ "${'$'}PNAME" != "toolsfv" ]; then echo BACKUP_FAILED_TARGET_NAME; exit 2; fi
            RO=${'$'}(cat "/sys/class/block/${'$'}PDEV/ro" 2>/dev/null || echo -1)
            if [ "${'$'}RO" != "0" ]; then echo BACKUP_FAILED_TARGET_RO; exit 2; fi
            set -e
            mkdir -p "${'$'}B"
            if [ -f $primary ]; then echo BACKUP_EXISTS_PRIMARY; else dd if="${'$'}D" of=$primaryTmp bs=4096 2>/dev/null && mv $primaryTmp $primary; fi
            if [ -f $persistent ]; then echo BACKUP_EXISTS_PERSISTENT; else dd if="${'$'}PERS" of=$persistentTmp bs=4096 2>/dev/null && mv $persistentTmp $persistent; fi
            if [ -f $primary ]; then
              if dd if=$primary of="${'$'}SEC.tmp" bs=4096 2>/dev/null; then mv "${'$'}SEC.tmp" "${'$'}SEC" || true; fi
            fi
            sync
            echo BACKUP_FILES:
            ls -l "${'$'}B" "${'$'}SEC"
            echo BACKUP_SHAS:
            sha256sum $primary $persistent "${'$'}SEC"
            LIVE=${'$'}(dd if="${'$'}D" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            PERS_LIVE=${'$'}(dd if="${'$'}PERS" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            PERS_BK=${'$'}(sha256sum $persistent | cut -d' ' -f1)
            PERS_VERIFIED=0
            if [ -n "${'$'}PERS_LIVE" ] && [ "${'$'}PERS_LIVE" = "${'$'}PERS_BK" ]; then PERS_VERIFIED=1; fi
            echo PERSISTENT_PATH=${'$'}PERS
            echo PERSISTENT_LIVE_SHA=${'$'}PERS_LIVE
            echo PERSISTENT_BACKUP_SHA=${'$'}PERS_BK
            echo PERSISTENT_VERIFIED=${'$'}PERS_VERIFIED
            BK=${'$'}(sha256sum $primary | cut -d' ' -f1)
            TSIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            BSIZE=${'$'}(stat -c %s $primary 2>/dev/null || wc -c < $primary)
            echo LIVE_SHA=${'$'}LIVE
            echo BACKUP_SHA=${'$'}BK
            echo TARGET_SIZE=${'$'}TSIZE
            echo BACKUP_SIZE=${'$'}BSIZE
            if [ "${'$'}BK" = "${'$'}LIVE" ] && [ "${'$'}TSIZE" -gt 0 ] && [ "${'$'}BSIZE" = "${'$'}TSIZE" ] && [ "${'$'}PERS_VERIFIED" = "1" ]; then echo BACKUP_VERIFIED=1; else echo BACKUP_VERIFIED=0; fi
        """.trimIndent()
        return RootShell.run(script, 60)
    }

    fun syncSecondary(backupDir: String): RootShell.Result {
        val primary = shq("$backupDir/toolsfv-orig.bin")
        val script = """
            P=$primary
            S=$SECONDARY
            if [ ! -f "${'$'}P" ]; then echo SYNC_NO_BACKUP; exit 1; fi
            if [ ! -d /data/local/tmp ]; then echo SYNC_FAILED; exit 2; fi
            if ! dd if="${'$'}P" of="${'$'}S.tmp" bs=4096 2>/dev/null; then echo SYNC_FAILED; exit 2; fi
            PSHA=${'$'}(sha256sum "${'$'}P" | cut -d' ' -f1)
            TSHA=${'$'}(sha256sum "${'$'}S.tmp" | cut -d' ' -f1)
            if [ -z "${'$'}PSHA" ] || [ "${'$'}PSHA" != "${'$'}TSHA" ]; then echo SYNC_FAILED; exit 2; fi
            mv "${'$'}S.tmp" "${'$'}S" && sync
            if [ -f "${'$'}S" ]; then echo SYNC_OK; else echo SYNC_FAILED; exit 2; fi
        """.trimIndent()
        return RootShell.run(script, 30)
    }

    fun preflight(backupDir: String, payloadPath: String): RootShell.Result {
        val script = """
            $TOOLSFV_RESOLVE
            $PDB_RESOLVE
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
            PDEV=${'$'}{REAL##*/}
            echo TARGET_SECTORS=${'$'}(cat "/sys/class/block/${'$'}PDEV/size" 2>/dev/null || echo -1)
            echo TARGET_RO=${'$'}(cat "/sys/class/block/${'$'}PDEV/ro" 2>/dev/null || echo -1)
            echo TARGET_PARTNAME=${'$'}(awk -F= '${'$'}1=="PARTNAME"{print ${'$'}2; exit}' "/sys/class/block/${'$'}PDEV/uevent" 2>/dev/null)
            DIST=1
            case "${'$'}REAL" in /dev/block/*) ;; *) DIST=0 ;; esac
            if [ "${'$'}TM" = "x" ] || [ "${'$'}TM" = "0:0" ]; then DIST=0; fi
            for R in /dev/block/by-name/* /dev/block/bootdevice/by-name/*; do
              [ -e "${'$'}R" ] || continue
              case "${'$'}{R##*/}" in toolsfv) continue ;; esac
              RR=${'$'}(readlink -f "${'$'}R" 2>/dev/null || echo "")
              if [ -n "${'$'}RR" ]; then
                MM=${'$'}(stat -c '%t:%T' "${'$'}RR" 2>/dev/null || echo y)
                if [ "${'$'}MM" = "${'$'}TM" ]; then DIST=0; echo CONFLICT_PART=${'$'}{R##*/}; fi
              fi
            done
            echo TARGET_DISTINCT=${'$'}DIST
            echo TOOLSFV_SHA=${'$'}(dd if="${'$'}D" bs=4096 2>/dev/null | sha256sum | cut -d' ' -f1)
            MISS=""
            for T in dd blockdev sha256sum od sync readlink stat cut tr wc awk df mv mkdir head cat ls tail id getprop dumpsys settings cmd resetprop; do
              command -v "${'$'}T" >/dev/null 2>&1 || MISS="${'$'}MISS ${'$'}T"
            done
            if [ -z "${'$'}MISS" ]; then echo TOOLS_OK=1; else echo TOOLS_OK=0; fi
            echo TOOLS_MISSING=${'$'}MISS
            FREE=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            [ -n "${'$'}FREE" ] || FREE=${'$'}(df -Pk /data 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            echo DF_FREE_KB=${'$'}{FREE:-0}
            echo BAT_CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            echo BAT_STATUS=${'$'}(cat /sys/class/power_supply/battery/status 2>/dev/null || echo unknown)
            echo KNOX_KG=${'$'}(getprop knox.kg.state 2>/dev/null | tr -d '\r')
            echo LOCK_TYPE=${'$'}(dumpsys lock_settings 2>/dev/null | awk '/CredentialType:/ { sub(/^[^:]*:[ ]*/, ""); print; exit }' | tr -d '\r' | tr '[:lower:]' '[:upper:]')
            echo AB_MAIN=${'$'}(settings get secure rampart_main_switch_enabled 2>/dev/null | tr -d '\r')
            echo AB_AUTO=${'$'}(settings get secure rampart_auto_enabled_switch_enabled 2>/dev/null | tr -d '\r')
            echo AB_STRICT=${'$'}(settings get secure rampart_strict_protection_switch_enabled 2>/dev/null | tr -d '\r')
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
            echo PERSISTENT_PATH=${'$'}PERS
            echo PERSISTENT_BYTE=${'$'}(if [ -n "${'$'}PERS" ]; then tail -c 1 "${'$'}PERS" 2>/dev/null | od -An -tx1 | tr -d ' \n'; fi)
            echo PDB=${'$'}(cmd persistent_data_block status 2>&1 | tr '\n' ';' | head -c 240)
            OTA=0
            for X in /data/ota_package /cache/fota /data/fota /data/misc/update_engine; do
              if [ -d "${'$'}X" ]; then C=${'$'}(ls -A "${'$'}X" 2>/dev/null | wc -l | tr -d ' '); OTA=${'$'}((OTA + C)); fi
            done
            if [ -e /cache/recovery/command ]; then OTA=${'$'}((OTA + 1)); fi
            echo OTA_COUNT=${'$'}OTA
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
        expectedTargetSize: Long,
        expectedBackupSha: String
    ): RootShell.Result {
        if (!Regex("^[0-9a-fA-F]{64}$").matches(expectedSha)) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_BAD_SHA")
        }
        val backupSha = expectedBackupSha.trim().lowercase()
        if (!Regex("^[0-9a-f]{64}$").matches(backupSha)) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_BAD_BACKUP_HASH")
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
        if (payloadBytes > expectedTargetSize) {
            return RootShell.Result(false, -1, "WRITE_STOPPED_PARTITION_TOO_SMALL")
        }
        val script = """
            $TOOLSFV_RESOLVE
            $PDB_RESOLVE
            B=${shq(backupDir)}
            P=${shq(payloadPath)}
            EXPECTED='$expectedSha'
            BYTES=$payloadBytes
            EXPECTED_REAL=${shq(expectedTargetReal)}
            EXPECTED_SIZE=$expectedTargetSize
            EXPECTED_BK='$backupSha'
            SEC=$SECONDARY
            BLOCKS=${'$'}(( (BYTES + 4095) / 4096 ))
            trap '' HUP INT TERM PIPE
            if [ "${'$'}(id -u)" != "0" ]; then echo WRITE_STOPPED_NO_ROOT; exit 2; fi
            if [ ! -b "${'$'}D" ]; then echo WRITE_STOPPED_NOT_BLOCK_DEVICE; exit 2; fi
            if [ -z "${'$'}PERS" ] || [ ! -b "${'$'}PERS" ]; then echo WRITE_STOPPED_PERSISTENT_MISSING; exit 2; fi
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) echo WRITE_STOPPED_BATTERY_UNKNOWN; exit 2;; esac
            if [ "${'$'}CAP" -gt 100 ]; then echo WRITE_STOPPED_BATTERY_UNKNOWN; exit 2; fi
            if [ "${'$'}CAP" -lt 20 ]; then echo WRITE_STOPPED_LOW_BATTERY; exit 2; fi
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r')
            if [ "${'$'}LOCK" != "1" ]; then echo WRITE_STOPPED_NOT_LOCKED; exit 2; fi
            VB=${'$'}(getprop ro.boot.verifiedbootstate 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
            if [ "${'$'}VB" = "orange" ]; then echo WRITE_STOPPED_UNLOCKED; exit 2; fi
            VBD=${'$'}(getprop ro.boot.vbmeta.device_state 2>/dev/null | tr -d '\r' | tr '[:upper:]' '[:lower:]')
            if [ "${'$'}VBD" = "unlocked" ]; then echo WRITE_STOPPED_UNLOCKED; exit 2; fi
            KNOX=${'$'}(getprop knox.kg.state 2>/dev/null | tr -d '\r')
            if [ "${'$'}KNOX" != "Completed" ]; then echo WRITE_STOPPED_KNOX_GUARD; exit 2; fi
            LOCK_TYPE=${'$'}(dumpsys lock_settings 2>/dev/null | awk '/CredentialType:/ { sub(/^[^:]*:[ ]*/, ""); print; exit }' | tr -d '\r' | tr '[:lower:]' '[:upper:]')
            if [ "${'$'}LOCK_TYPE" != "NONE" ]; then echo WRITE_STOPPED_SCREEN_LOCK; exit 2; fi
            AB_MAIN=${'$'}(settings get secure rampart_main_switch_enabled 2>/dev/null | tr -d '\r')
            AB_AUTO=${'$'}(settings get secure rampart_auto_enabled_switch_enabled 2>/dev/null | tr -d '\r')
            AB_STRICT=${'$'}(settings get secure rampart_strict_protection_switch_enabled 2>/dev/null | tr -d '\r')
            if [ "${'$'}AB_MAIN" != "0" ] || [ "${'$'}AB_AUTO" != "0" ] || { [ "${'$'}AB_STRICT" != "0" ] && [ "${'$'}AB_STRICT" != "null" ]; }; then echo WRITE_STOPPED_AUTO_BLOCKER; exit 2; fi
            echo PERSISTENT_PATH=${'$'}PERS
            PB=${'$'}(tail -c 1 "${'$'}PERS" 2>/dev/null | od -An -tx1 | tr -d ' \n')
            if [ "${'$'}PB" != "01" ]; then echo WRITE_STOPPED_OEM_OFF; exit 2; fi
            OTA=0
            for X in /data/ota_package /cache/fota /data/fota /data/misc/update_engine; do
              if [ -d "${'$'}X" ]; then C=${'$'}(ls -A "${'$'}X" 2>/dev/null | wc -l | tr -d ' '); OTA=${'$'}((OTA + C)); fi
            done
            if [ -e /cache/recovery/command ]; then OTA=${'$'}((OTA + 1)); fi
            if [ "${'$'}OTA" != "0" ]; then echo WRITE_STOPPED_OTA_PENDING; exit 2; fi
            REAL=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
            case "${'$'}REAL" in /dev/block/*) ;; *) echo WRITE_STOPPED_BAD_TARGET; exit 2 ;; esac
            if [ "${'$'}REAL" != "${'$'}EXPECTED_REAL" ]; then echo WRITE_STOPPED_TARGET_CHANGED; exit 2; fi
            TM=${'$'}(stat -c '%t:%T' "${'$'}REAL" 2>/dev/null || echo x)
            if [ "${'$'}TM" = "x" ] || [ "${'$'}TM" = "0:0" ]; then echo WRITE_STOPPED_BAD_TARGET; exit 2; fi
            PDEV=${'$'}{REAL##*/}
            PNAME=${'$'}(awk -F= '${'$'}1=="PARTNAME"{print ${'$'}2; exit}' "/sys/class/block/${'$'}PDEV/uevent" 2>/dev/null)
            if [ "${'$'}PNAME" != "toolsfv" ]; then echo WRITE_STOPPED_TARGET_NAME; exit 2; fi
            RO=${'$'}(cat "/sys/class/block/${'$'}PDEV/ro" 2>/dev/null || echo -1)
            if [ "${'$'}RO" != "0" ]; then echo WRITE_STOPPED_TARGET_READONLY; exit 2; fi
            for R in /dev/block/by-name/* /dev/block/bootdevice/by-name/*; do
              [ -e "${'$'}R" ] || continue
              case "${'$'}{R##*/}" in toolsfv) continue ;; esac
              RR=${'$'}(readlink -f "${'$'}R" 2>/dev/null || echo "")
              if [ -n "${'$'}RR" ]; then
                MM=${'$'}(stat -c '%t:%T' "${'$'}RR" 2>/dev/null || echo y)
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
                BS=${'$'}(stat -c %s "${'$'}C" 2>/dev/null || wc -c < "${'$'}C")
                if [ "${'$'}S" = "${'$'}CUR" ] && [ "${'$'}S" = "${'$'}EXPECTED_BK" ] && [ "${'$'}BS" = "${'$'}SIZE" ]; then BK="${'$'}C"; ORIG="${'$'}S"; break; fi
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
            (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
            echo DD_RC=${'$'}RC
            RB1=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}BLOCKS 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            RB2=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}BLOCKS 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            TAIL_AFTER=${'$'}(dd if="${'$'}D" bs=512 skip=${'$'}(( BYTES / 512 )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            echo READBACK_SHA=${'$'}RB1
            echo READBACK_SHA2=${'$'}RB2
            echo TAIL_AFTER=${'$'}TAIL_AFTER
            if [ "${'$'}RC" = "0" ] && [ "${'$'}RB1" = "${'$'}EXPECTED" ] && [ "${'$'}RB2" = "${'$'}EXPECTED" ] && [ "${'$'}TAIL_BEFORE" = "${'$'}TAIL_AFTER" ]; then
              echo WRITE_GOOD
            else
              echo WRITE_DIFFERS
              RESTORED=0
              for TRY in 1 2; do
                dd if="${'$'}BK" of="${'$'}D" bs=4096 conv=notrunc,fsync 2>&1
                RRC=${'$'}?
                sync
                (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
                BYTES_ORIG=${'$'}(stat -c %s "${'$'}BK" 2>/dev/null || wc -c < "${'$'}BK")
                REST=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES_ORIG + 4095) / 4096 )) 2>/dev/null | head -c "${'$'}BYTES_ORIG" | sha256sum | cut -d' ' -f1)
                echo RESTORE_DD_RC=${'$'}RRC
                echo RESTORE_SHA=${'$'}REST
                if [ "${'$'}RRC" = "0" ] && [ "${'$'}REST" = "${'$'}ORIG" ]; then RESTORED=1; break; fi
              done
              if [ "${'$'}RESTORED" = "1" ]; then echo RESTORED; else echo RESTORE_FAILED; fi
            fi
            svc power stayon false >/dev/null 2>&1
        """.trimIndent()
        return RootShell.run(script, 240)
    }

    fun reboot(): RootShell.Result = RootShell.run("sync; (svc power reboot || reboot) 2>/dev/null", 20)

    fun restore(backupDir: String, expectUnlocked: Boolean = false, expectedBackupSha: String = ""): RootShell.Result {
        val expectedLock = if (expectUnlocked) "0" else "1"
        val backupSha = expectedBackupSha.trim().lowercase()
        if (!Regex("^[0-9a-f]{64}$").matches(backupSha)) {
            return RootShell.Result(false, -1, "RESTORE_FAILED_BACKUP_HASH")
        }
        val script = """
            $TOOLSFV_RESOLVE
            B=${shq(backupDir)}
            SEC=$SECONDARY
            EXPECTED_LOCK='$expectedLock'
            EXPECTED_BK='$backupSha'
            trap '' HUP INT TERM PIPE
            BK=""
            FOUND=0
            for C in "${'$'}B/toolsfv-orig.bin" "${'$'}SEC"; do
              if [ -f "${'$'}C" ]; then
                FOUND=1
                S=${'$'}(sha256sum "${'$'}C" | cut -d' ' -f1)
                if [ "${'$'}S" = "${'$'}EXPECTED_BK" ]; then BK="${'$'}C"; break; fi
              fi
            done
            if [ -z "${'$'}BK" ]; then
              if [ "${'$'}FOUND" = "1" ]; then echo RESTORE_FAILED_BACKUP_CHANGED; else echo NO_BACKUP; fi
              exit 1
            fi
            if [ "${'$'}(id -u)" != "0" ]; then echo RESTORE_FAILED_NO_ROOT; exit 2; fi
            if [ ! -b "${'$'}D" ]; then echo RESTORE_FAILED_NOT_BLOCK; exit 2; fi
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r')
            if [ "${'$'}LOCK" != "${'$'}EXPECTED_LOCK" ]; then echo RESTORE_FAILED_LOCK_STATE; exit 2; fi
            REAL=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
            case "${'$'}REAL" in /dev/block/*) ;; *) echo RESTORE_FAILED_BAD_TARGET; exit 2 ;; esac
            TM=${'$'}(stat -c '%t:%T' "${'$'}REAL" 2>/dev/null || echo x)
            if [ "${'$'}TM" = "x" ] || [ "${'$'}TM" = "0:0" ]; then echo RESTORE_FAILED_BAD_TARGET; exit 2; fi
            PDEV=${'$'}{REAL##*/}
            PNAME=${'$'}(awk -F= '${'$'}1=="PARTNAME"{print ${'$'}2; exit}' "/sys/class/block/${'$'}PDEV/uevent" 2>/dev/null)
            if [ "${'$'}PNAME" != "toolsfv" ]; then echo RESTORE_FAILED_TARGET_NAME; exit 2; fi
            RO=${'$'}(cat "/sys/class/block/${'$'}PDEV/ro" 2>/dev/null || echo -1)
            if [ "${'$'}RO" != "0" ]; then echo RESTORE_FAILED_TARGET_READONLY; exit 2; fi
            for R in /dev/block/by-name/* /dev/block/bootdevice/by-name/*; do
              [ -e "${'$'}R" ] || continue
              case "${'$'}{R##*/}" in toolsfv) continue ;; esac
              RR=${'$'}(readlink -f "${'$'}R" 2>/dev/null || echo "")
              if [ -n "${'$'}RR" ]; then
                MM=${'$'}(stat -c '%t:%T' "${'$'}RR" 2>/dev/null || echo y)
                if [ "${'$'}MM" = "${'$'}TM" ]; then echo RESTORE_FAILED_TARGET_CONFLICT; exit 2; fi
              fi
            done
            ORIG=${'$'}(sha256sum "${'$'}BK" | cut -d' ' -f1)
            if [ "${'$'}ORIG" != "${'$'}EXPECTED_BK" ]; then echo RESTORE_FAILED_BACKUP_CHANGED; exit 2; fi
            SIZE=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
            BYTES=${'$'}(stat -c %s "${'$'}BK" 2>/dev/null || wc -c < "${'$'}BK")
            if [ "${'$'}SIZE" -le 0 ] || [ "${'$'}BYTES" -le 0 ] || [ "${'$'}BYTES" != "${'$'}SIZE" ]; then echo RESTORE_FAILED_BACKUP_SIZE; exit 2; fi
            echo BACKUP_FILE=${'$'}BK
            echo TARGET_SIZE=${'$'}SIZE
            dd if="${'$'}BK" of="${'$'}D" bs=4096 conv=notrunc,fsync 2>&1
            RC=${'$'}?
            sync
            (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
            REST1=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES + 4095) / 4096 )) 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            REST2=${'$'}(dd if="${'$'}D" bs=4096 count=${'$'}(( (BYTES + 4095) / 4096 )) 2>/dev/null | head -c "${'$'}BYTES" | sha256sum | cut -d' ' -f1)
            echo DD_RC=${'$'}RC
            echo RESTORE_SHA=${'$'}REST1
            echo RESTORE_SHA2=${'$'}REST2
            echo ORIG_SHA=${'$'}ORIG
            if [ "${'$'}RC" = "0" ] && [ "${'$'}REST1" = "${'$'}ORIG" ] && [ "${'$'}REST2" = "${'$'}ORIG" ]; then echo RESTORE_GOOD; else echo RESTORE_FAILED; fi
        """.trimIndent()
        return RootShell.run(script, 180)
    }
}
