package dev.oneunlock.app.system

import dev.oneunlock.app.core.S23Profile
import java.io.File

object S23Ops {
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private val PART_RESOLVE = """
        part_path() {
          WANT="${'$'}1"
          for C in "/dev/block/by-name/${'$'}WANT" /dev/block/bootdevice/by-name/"${'$'}WANT" /dev/block/platform/*/*/by-name/"${'$'}WANT" /dev/block/platform/*/by-name/"${'$'}WANT"; do
            if [ -b "${'$'}C" ]; then printf '%s\n' "${'$'}C"; return 0; fi
          done
          return 1
        }
        part_check() {
          P="${'$'}1"; D="${'$'}2"; BLOCKS="${'$'}3"
          if [ -z "${'$'}D" ] || [ ! -b "${'$'}D" ]; then echo "PART_FAIL=${'$'}P:missing"; return 1; fi
          R=${'$'}(readlink -f "${'$'}D" 2>/dev/null || echo "${'$'}D")
          case "${'$'}R" in /dev/block/*) ;; *) echo "PART_FAIL=${'$'}P:bad_target"; return 1 ;; esac
          DEV=${'$'}{R##*/}
          NM=${'$'}(awk -F= '${'$'}1=="PARTNAME"{print ${'$'}2; exit}' "/sys/class/block/${'$'}DEV/uevent" 2>/dev/null)
          if [ "${'$'}NM" != "${'$'}P" ]; then echo "PART_FAIL=${'$'}P:name"; return 1; fi
          RO=${'$'}(cat "/sys/class/block/${'$'}DEV/ro" 2>/dev/null || echo -1)
          if [ "${'$'}RO" != "0" ]; then echo "PART_FAIL=${'$'}P:ro"; return 1; fi
          SZ=${'$'}(blockdev --getsize64 "${'$'}D" 2>/dev/null || echo 0)
          NEED=${'$'}(( BLOCKS * 4096 ))
          if [ "${'$'}SZ" -lt "${'$'}NEED" ]; then echo "PART_FAIL=${'$'}P:size"; return 1; fi
          PU=${'$'}(printf '%s' "${'$'}P" | tr '[:lower:]' '[:upper:]')
          echo "PART_${'$'}{PU}_SIZE=${'$'}SZ"
          echo "PART_${'$'}{PU}_REAL=${'$'}R"
          return 0
        }
    """.trimIndent()

    private val ROOT_TOOLS = listOf(
        "dd", "blockdev", "sha256sum", "od", "sync", "readlink", "stat", "cut", "tr", "wc",
        "awk", "df", "mv", "mkdir", "head", "cat", "ls", "tail", "id", "getprop", "setprop",
        "chmod", "rm", "sleep", "head"
    ).distinct().joinToString(" ")

    private fun partLines(): String = S23Partitions.all.joinToString("\n") { "check_one ${it.name} ${it.blocks}" }

    private fun backupPartLines(): String = S23Partitions.all.joinToString("\n") { "backup_one ${it.name} ${it.blocks} ${it.fileName} || fail BACKUP_STOPPED_PART" }

    private fun backupHashLines(): String = S23Partitions.all.joinToString("\n") { p ->
        """
            BF="${'$'}B/${p.fileName}"
            if [ -f "${'$'}BF" ]; then
              echo "BACKUP_${p.name.uppercase()}_SHA=${'$'}(sha256sum "${'$'}BF" | cut -d' ' -f1)"
              echo "BACKUP_${p.name.uppercase()}_SIZE=${'$'}(stat -c %s "${'$'}BF" 2>/dev/null || wc -c < "${'$'}BF")"
            else
              echo "BACKUP_${p.name.uppercase()}_SHA=missing"
              echo "BACKUP_${p.name.uppercase()}_SIZE=0"
            fi
        """.trimIndent()
    }

    fun preflight(backupDir: String, minBytes: Long, fullBytes: Long): RootShell.Result {
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            MIN_BYTES=$minBytes
            FULL_BYTES=$fullBytes
            echo UID=${'$'}(id -u)
            echo MODEL=${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n')
            echo BOOTLOADER=${'$'}(getprop ro.boot.bootloader 2>/dev/null | tr -d '\r\n')
            echo BUILD=${'$'}(getprop ro.build.version.incremental 2>/dev/null | tr -d '\r\n')
            echo FLASH_LOCKED=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r\n')
            echo VB_STATE=${'$'}(getprop ro.boot.vbmeta.device_state 2>/dev/null | tr -d '\r\n')
            echo VERIFIED_BOOT=${'$'}(getprop ro.boot.verifiedbootstate 2>/dev/null | tr -d '\r\n')
            echo SQT=${'$'}(getprop persist.sqt.activated 2>/dev/null | tr -d '\r\n')
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            echo BAT_CAP=${'$'}CAP
            echo DF_FREE_KB=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            MISS=""
            for T in $ROOT_TOOLS; do command -v "${'$'}T" >/dev/null 2>&1 || MISS="${'$'}MISS ${'$'}T"; done
            if [ -z "${'$'}MISS" ]; then echo TOOLS_OK=1; else echo TOOLS_OK=0; fi
            echo TOOLS_MISSING=${'$'}MISS
            check_one() {
              P="${'$'}1"; N="${'$'}2"
              D=${'$'}(part_path "${'$'}P")
              part_check "${'$'}P" "${'$'}D" "${'$'}N"
            }
            ${partLines()}
            UEFI_D=${'$'}(part_path uefi)
            TOOLSFV_D=${'$'}(part_path toolsfv)
            VAR_D=${'$'}(part_path uefivarstore)
            PARAM_D=${'$'}(part_path param)
            if [ -b "${'$'}UEFI_D" ]; then echo UEFI_SHA=${'$'}(dd if="${'$'}UEFI_D" bs=4096 count=1280 2>/dev/null | sha256sum | cut -d' ' -f1); else echo UEFI_SHA=missing; fi
            if [ -b "${'$'}TOOLSFV_D" ]; then
              echo TOOLSFV_SHA=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | sha256sum | cut -d' ' -f1)
              echo TOOLSFV_MIN_SHA=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}MIN_BYTES" | sha256sum | cut -d' ' -f1)
              echo TOOLSFV_FULL_SHA=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}FULL_BYTES" | sha256sum | cut -d' ' -f1)
            else
              echo TOOLSFV_SHA=missing; echo TOOLSFV_MIN_SHA=missing; echo TOOLSFV_FULL_SHA=missing
            fi
            if [ -b "${'$'}VAR_D" ]; then echo UEFIVARSTORE_SHA=${'$'}(dd if="${'$'}VAR_D" bs=4096 count=128 2>/dev/null | sha256sum | cut -d' ' -f1); else echo UEFIVARSTORE_SHA=missing; fi
            if [ -b "${'$'}PARAM_D" ]; then
              echo PARAM_SHA=${'$'}(dd if="${'$'}PARAM_D" bs=4096 count=2560 2>/dev/null | sha256sum | cut -d' ' -f1)
              echo PARAM_BOOTINGNOW=${'$'}(dd if="${'$'}PARAM_D" bs=4 count=1 2>/dev/null | od -An -tu4 | tr -d ' \n')
              echo KPARAM_HEX=${'$'}(dd if="${'$'}PARAM_D" bs=4096 skip=2304 count=1 2>/dev/null | od -An -tx1 -N4 | tr -d ' \n')
            else
              echo PARAM_SHA=missing; echo PARAM_BOOTINGNOW=-1; echo KPARAM_HEX=missing
            fi
            ${backupHashLines()}
            echo LATCH_PARAM_EXISTS=${'$'}(if [ -f "${'$'}B/param_before_latch.img" ]; then echo 1; else echo 0; fi)
            echo LATCH_LOGFS_EXISTS=${'$'}(if [ -f "${'$'}B/logfs_before_latch.img" ]; then echo 1; else echo 0; fi)
        """.trimIndent()
        return RootShell.run(script, 60)
    }

    fun backup(backupDir: String): RootShell.Result {
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            TMPD="${'$'}B/.stage"
            cleanup() { rm -rf "${'$'}TMPD"; }
            fail() { echo "${'$'}1"; cleanup; exit 2; }
            [ "${'$'}(id -u)" = "0" ] || fail BACKUP_STOPPED_NO_ROOT
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) fail BACKUP_STOPPED_BATTERY_UNKNOWN;; esac
            [ "${'$'}CAP" -ge 50 ] || fail BACKUP_STOPPED_LOW_BATTERY
            mkdir -p "${'$'}B" || fail BACKUP_STOPPED_MKDIR
            FREE=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            case "${'$'}FREE" in ''|*[!0-9]*) fail BACKUP_STOPPED_SPACE_UNKNOWN;; esac
            [ "${'$'}FREE" -ge 230000 ] || fail BACKUP_STOPPED_LOW_SPACE
            for F in ${S23Partitions.all.joinToString(" ") { "\"${'$'}B/${it.fileName}\"" }}; do
              [ -e "${'$'}F" ] && fail BACKUP_STOPPED_EXISTS
            done
            rm -rf "${'$'}TMPD"
            mkdir -p "${'$'}TMPD" || fail BACKUP_STOPPED_MKDIR
            trap '' HUP INT TERM PIPE
            backup_one() {
              P="${'$'}1"; N="${'$'}2"; F="${'$'}3"
              D=${'$'}(part_path "${'$'}P")
              part_check "${'$'}P" "${'$'}D" "${'$'}N" || return 1
              T="${'$'}TMPD/${'$'}F"
              dd if="${'$'}D" of="${'$'}T" bs=4096 count="${'$'}N" 2>/dev/null || { echo "BACKUP_STOPPED_READ=${'$'}P"; return 1; }
              SZ=${'$'}(stat -c %s "${'$'}T" 2>/dev/null || wc -c < "${'$'}T")
              [ "${'$'}SZ" = "${'$'}(( N * 4096 ))" ] || { echo "BACKUP_STOPPED_READ=${'$'}P"; return 1; }
              SHA=${'$'}(sha256sum "${'$'}T" | cut -d' ' -f1)
              chmod 644 "${'$'}T" 2>/dev/null || true
              PU=${'$'}(printf '%s' "${'$'}P" | tr '[:lower:]' '[:upper:]')
              echo "PART_${'$'}{PU}_SHA=${'$'}SHA"
              echo "PART_${'$'}{PU}_SIZE=${'$'}SZ"
              return 0
            }
            ${backupPartLines()}
            sync
            for F in ${S23Partitions.all.joinToString(" ") { it.fileName }}; do
              if ! mv "${'$'}TMPD/${'$'}F" "${'$'}B/${'$'}F"; then
                for G in ${S23Partitions.all.joinToString(" ") { it.fileName }}; do rm -f "${'$'}B/${'$'}G"; done
                fail BACKUP_STOPPED_MOVE
              fi
            done
            sync
            cleanup
            echo BACKUP_GOOD
        """.trimIndent()
        return RootShell.run(script, 180)
    }

    fun prepare(
        backupDir: String,
        uefiPath: String,
        toolsMinPath: String,
        varstorePath: String,
        kparamBlockPath: String,
        expectedUefiSha: String,
        expectedToolsSha: String,
        expectedVarSha: String,
        expectedKparamSha: String,
        minBytes: Long,
        model: String,
        profile: S23Profile
    ): RootShell.Result {
        val minBlocks = minBytes / 4096L
        val requiredBl = profile.testedBootloader.orEmpty()
        val stockUefi = profile.stockUefi5mSha256.orEmpty()
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            U=${shq(uefiPath)}
            T=${shq(toolsMinPath)}
            V=${shq(varstorePath)}
            K=${shq(kparamBlockPath)}
            EXP_MODEL=${shq(model)}
            EXP_BL=${shq(requiredBl)}
            EXP_STOCK_UEFI=${shq(stockUefi)}
            ABL_BUILD=${shq(profile.ablBuild)}
            EXP_UEFI=${shq(expectedUefiSha)}
            EXP_MIN=${shq(expectedToolsSha)}
            EXP_VAR=${shq(expectedVarSha)}
            EXP_K=${shq(expectedKparamSha)}
            MIN_BYTES=$minBytes
            MIN_BLOCKS=$minBlocks
            UEFI_BYTES=5242880
            VAR_BYTES=524288
            fail() { echo "${'$'}1"; exit 2; }
            [ "${'$'}(id -u)" = "0" ] || fail PREPARE_STOPPED_NO_ROOT
            [ "${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n' | cut -d/ -f1 | tr '[:lower:]' '[:upper:]')" = "${'$'}EXP_MODEL" ] || fail PREPARE_STOPPED_MODEL
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r\n')
            [ "${'$'}LOCK" = "1" ] || fail PREPARE_STOPPED_NOT_LOCKED
            DEVST=${'$'}(getprop ro.boot.vbmeta.device_state 2>/dev/null | tr -d '\r\n')
            [ "${'$'}DEVST" = "locked" ] || fail PREPARE_STOPPED_NOT_LOCKED
            VBS=${'$'}(getprop ro.boot.verifiedbootstate 2>/dev/null | tr -d '\r\n' | tr '[:upper:]' '[:lower:]')
            [ "${'$'}VBS" != "orange" ] || fail PREPARE_STOPPED_UNLOCKED
            BL=${'$'}(getprop ro.boot.bootloader 2>/dev/null | tr -d '\r\n')
            if [ -n "${'$'}EXP_BL" ]; then
              case "${'$'}BL" in *"${'$'}EXP_BL"*) ;; *) fail PREPARE_STOPPED_BOOTLOADER;; esac
            fi
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) fail PREPARE_STOPPED_BATTERY_UNKNOWN;; esac
            [ "${'$'}CAP" -ge 50 ] || fail PREPARE_STOPPED_LOW_BATTERY
            mkdir -p "${'$'}B" || fail PREPARE_STOPPED_NO_BACKUP
            FREE=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            case "${'$'}FREE" in ''|*[!0-9]*) fail PREPARE_STOPPED_SPACE_UNKNOWN;; esac
            [ "${'$'}FREE" -ge 20000 ] || fail PREPARE_STOPPED_LOW_SPACE
            for F in "${'$'}B/uefi.img" "${'$'}B/toolsfv.img" "${'$'}B/uefivarstore.img" "${'$'}B/param.img"; do
              [ -f "${'$'}F" ] || fail PREPARE_STOPPED_NO_BACKUP
            done
            [ -f "${'$'}U" ] || fail PREPARE_STOPPED_BAD_UEFI
            [ "${'$'}(stat -c %s "${'$'}U" 2>/dev/null || wc -c < "${'$'}U")" = "${'$'}UEFI_BYTES" ] || fail PREPARE_STOPPED_BAD_UEFI
            [ "${'$'}(sha256sum "${'$'}U" | cut -d' ' -f1)" = "${'$'}EXP_UEFI" ] || fail PREPARE_STOPPED_BAD_UEFI
            [ -f "${'$'}T" ] || fail PREPARE_STOPPED_BAD_TOOLSFV
            [ "${'$'}(stat -c %s "${'$'}T" 2>/dev/null || wc -c < "${'$'}T")" = "${'$'}MIN_BYTES" ] || fail PREPARE_STOPPED_BAD_TOOLSFV
            [ "${'$'}(sha256sum "${'$'}T" | cut -d' ' -f1)" = "${'$'}EXP_MIN" ] || fail PREPARE_STOPPED_BAD_TOOLSFV
            [ -f "${'$'}V" ] || fail PREPARE_STOPPED_BAD_VARSTORE
            [ "${'$'}(stat -c %s "${'$'}V" 2>/dev/null || wc -c < "${'$'}V")" = "${'$'}VAR_BYTES" ] || fail PREPARE_STOPPED_BAD_VARSTORE
            [ "${'$'}(sha256sum "${'$'}V" | cut -d' ' -f1)" = "${'$'}EXP_VAR" ] || fail PREPARE_STOPPED_BAD_VARSTORE
            [ -f "${'$'}K" ] || fail PREPARE_STOPPED_BAD_KPARAM
            [ "${'$'}(stat -c %s "${'$'}K" 2>/dev/null || wc -c < "${'$'}K")" = "4096" ] || fail PREPARE_STOPPED_BAD_KPARAM
            [ "${'$'}(sha256sum "${'$'}K" | cut -d' ' -f1)" = "${'$'}EXP_K" ] || fail PREPARE_STOPPED_BAD_KPARAM

            UEFI_D=${'$'}(part_path uefi); part_check uefi "${'$'}UEFI_D" 1280 || fail PREPARE_STOPPED_PARTITION
            TOOLSFV_D=${'$'}(part_path toolsfv); part_check toolsfv "${'$'}TOOLSFV_D" 512 || fail PREPARE_STOPPED_PARTITION
            VAR_D=${'$'}(part_path uefivarstore); part_check uefivarstore "${'$'}VAR_D" 128 || fail PREPARE_STOPPED_PARTITION
            PARAM_D=${'$'}(part_path param); part_check param "${'$'}PARAM_D" 2560 || fail PREPARE_STOPPED_PARTITION

            trap '' HUP INT TERM PIPE
            UEFI_ALREADY=0
            LIVE_UEFI=${'$'}(dd if="${'$'}UEFI_D" bs=4096 count=1280 2>/dev/null | sha256sum | cut -d' ' -f1)
            if [ "${'$'}LIVE_UEFI" = "${'$'}EXP_UEFI" ]; then
              UEFI_ALREADY=1
              if [ -n "${'$'}ABL_BUILD" ]; then
                case "${'$'}BL" in *"${'$'}ABL_BUILD"*) fail PREPARE_STOPPED_ON_DYI3_USE_UNLOCK;; esac
              fi
            else
              BK_UEFI=${'$'}(sha256sum "${'$'}B/uefi.img" | cut -d' ' -f1)
              [ "${'$'}BK_UEFI" = "${'$'}LIVE_UEFI" ] || fail PREPARE_STOPPED_BACKUP_STALE_UEFI
              if [ -n "${'$'}EXP_STOCK_UEFI" ]; then
                [ "${'$'}BK_UEFI" = "${'$'}EXP_STOCK_UEFI" ] || fail PREPARE_STOPPED_NOT_STOCK_UEFI
              fi
            fi

            TOOLS_ALREADY=0
            LIVE_TOOLS_FULL=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | sha256sum | cut -d' ' -f1)
            LIVE_TOOLS_PREFIX=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}MIN_BYTES" | sha256sum | cut -d' ' -f1)
            if [ "${'$'}LIVE_TOOLS_PREFIX" = "${'$'}EXP_MIN" ]; then
              TOOLS_ALREADY=1
            else
              BK_TOOLS=${'$'}(sha256sum "${'$'}B/toolsfv.img" | cut -d' ' -f1)
              [ "${'$'}BK_TOOLS" = "${'$'}LIVE_TOOLS_FULL" ] || fail PREPARE_STOPPED_BACKUP_STALE_TOOLSFV
            fi

            VAR_ALREADY=0
            LIVE_VAR=${'$'}(dd if="${'$'}VAR_D" bs=4096 count=128 2>/dev/null | sha256sum | cut -d' ' -f1)
            if [ "${'$'}LIVE_VAR" = "${'$'}EXP_VAR" ]; then
              VAR_ALREADY=1
            else
              BK_VAR=${'$'}(sha256sum "${'$'}B/uefivarstore.img" | cut -d' ' -f1)
              [ "${'$'}BK_VAR" = "${'$'}LIVE_VAR" ] || fail PREPARE_STOPPED_BACKUP_STALE_VARSTORE
            fi

            KPARAM_ALREADY=0
            KHEX=${'$'}(dd if="${'$'}PARAM_D" bs=4096 skip=2304 count=1 2>/dev/null | od -An -tx1 -N4 | tr -d ' \n')
            case "${'$'}KHEX" in
              444d4944) KPARAM_ALREADY=1 ;;
              444c4f57) ;;
              *) fail PREPARE_STOPPED_BAD_KPARAM ;;
            esac
            if [ "${'$'}KPARAM_ALREADY" = "0" ]; then
              LIVE_PARAM=${'$'}(dd if="${'$'}PARAM_D" bs=4096 count=2560 2>/dev/null | sha256sum | cut -d' ' -f1)
              BK_PARAM=${'$'}(sha256sum "${'$'}B/param.img" | cut -d' ' -f1)
              [ "${'$'}BK_PARAM" = "${'$'}LIVE_PARAM" ] || fail PREPARE_STOPPED_BACKUP_STALE_PARAM
            fi

            if [ "${'$'}UEFI_ALREADY" = "0" ]; then
              echo UEFI_WRITING
              dd if="${'$'}U" of="${'$'}UEFI_D" bs=4096 count=1280 conv=notrunc,fsync 2>/dev/null || fail PREPARE_STOPPED_UEFI_WRITE
              sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
              RB=${'$'}(dd if="${'$'}UEFI_D" bs=4096 count=1280 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB" != "${'$'}EXP_UEFI" ]; then
                dd if="${'$'}B/uefi.img" of="${'$'}UEFI_D" bs=4096 count=1280 conv=notrunc,fsync 2>/dev/null || true
                sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
                RB2=${'$'}(dd if="${'$'}UEFI_D" bs=4096 count=1280 2>/dev/null | sha256sum | cut -d' ' -f1)
                if [ "${'$'}RB2" = "${'$'}(sha256sum "${'$'}B/uefi.img" | cut -d' ' -f1)" ]; then echo PREPARE_RESTORED_UEFI; else echo PREPARE_RESTORE_FAILED_UEFI; fi
                fail PREPARE_STOPPED_UEFI_WRITE
              fi
              echo UEFI_WRITE_GOOD
            else
              echo UEFI_ALREADY_GOOD
            fi

            if [ "${'$'}TOOLS_ALREADY" = "0" ]; then
              echo TOOLSFV_WRITING
              TAIL_BEFORE=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 skip="${'$'}MIN_BLOCKS" count=${'$'}(( 512 - MIN_BLOCKS )) 2>/dev/null | sha256sum | cut -d' ' -f1)
              dd if="${'$'}T" of="${'$'}TOOLSFV_D" bs=4096 count="${'$'}MIN_BLOCKS" conv=notrunc,fsync 2>/dev/null || fail PREPARE_STOPPED_TOOLSFV_WRITE
              sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
              RB_PREFIX=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}MIN_BYTES" | sha256sum | cut -d' ' -f1)
              TAIL_AFTER=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 skip="${'$'}MIN_BLOCKS" count=${'$'}(( 512 - MIN_BLOCKS )) 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB_PREFIX" != "${'$'}EXP_MIN" ] || [ "${'$'}TAIL_AFTER" != "${'$'}TAIL_BEFORE" ]; then
                dd if="${'$'}B/toolsfv.img" of="${'$'}TOOLSFV_D" bs=4096 count=512 conv=notrunc,fsync 2>/dev/null || true
                sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
                RB2=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | sha256sum | cut -d' ' -f1)
                if [ "${'$'}RB2" = "${'$'}(sha256sum "${'$'}B/toolsfv.img" | cut -d' ' -f1)" ]; then echo PREPARE_RESTORED_TOOLSFV; else echo PREPARE_RESTORE_FAILED_TOOLSFV; fi
                fail PREPARE_STOPPED_TOOLSFV_WRITE
              fi
              echo TOOLSFV_WRITE_GOOD
            else
              echo TOOLSFV_ALREADY_GOOD
            fi

            if [ "${'$'}VAR_ALREADY" = "0" ]; then
              echo VARSTORE_WRITING
              dd if="${'$'}V" of="${'$'}VAR_D" bs=4096 count=128 conv=notrunc,fsync 2>/dev/null || fail PREPARE_STOPPED_VARSTORE_WRITE
              sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
              RB=${'$'}(dd if="${'$'}VAR_D" bs=4096 count=128 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB" != "${'$'}EXP_VAR" ]; then
                dd if="${'$'}B/uefivarstore.img" of="${'$'}VAR_D" bs=4096 count=128 conv=notrunc,fsync 2>/dev/null || true
                sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
                RB2=${'$'}(dd if="${'$'}VAR_D" bs=4096 count=128 2>/dev/null | sha256sum | cut -d' ' -f1)
                if [ "${'$'}RB2" = "${'$'}(sha256sum "${'$'}B/uefivarstore.img" | cut -d' ' -f1)" ]; then echo PREPARE_RESTORED_VARSTORE; else echo PREPARE_RESTORE_FAILED_VARSTORE; fi
                fail PREPARE_STOPPED_VARSTORE_WRITE
              fi
              echo VARSTORE_WRITE_GOOD
            else
              echo VARSTORE_ALREADY_GOOD
            fi

            if [ "${'$'}KPARAM_ALREADY" = "0" ]; then
              echo KPARAM_WRITING
              dd if="${'$'}K" of="${'$'}PARAM_D" bs=4096 seek=2304 count=1 conv=notrunc,fsync 2>/dev/null || fail PREPARE_STOPPED_KPARAM_WRITE
              sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
              RB=${'$'}(dd if="${'$'}PARAM_D" bs=4096 skip=2304 count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB" != "${'$'}EXP_K" ]; then
                dd if="${'$'}B/param.img" of="${'$'}PARAM_D" bs=4096 skip=2304 seek=2304 count=1 conv=notrunc,fsync 2>/dev/null || true
                sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
                RB2=${'$'}(dd if="${'$'}PARAM_D" bs=4096 skip=2304 count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
                ORIG=${'$'}(dd if="${'$'}B/param.img" bs=4096 skip=2304 count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
                if [ "${'$'}RB2" = "${'$'}ORIG" ]; then echo PREPARE_RESTORED_KPARAM; else echo PREPARE_RESTORE_FAILED_KPARAM; fi
                fail PREPARE_STOPPED_KPARAM_WRITE
              fi
              echo KPARAM_WRITE_GOOD
            else
              echo KPARAM_ALREADY_GOOD
            fi

            SQT=${'$'}(getprop persist.sqt.activated 2>/dev/null | tr -d '\r\n')
            if [ "${'$'}SQT" != "true" ]; then
              setprop persist.sqt.activated true 2>/dev/null || true
              sleep 1
              SQT=${'$'}(getprop persist.sqt.activated 2>/dev/null | tr -d '\r\n')
            fi
            RP=""
            for C in resetprop /data/adb/ksu/bin/resetprop /data/adb/magisk/resetprop /data/adb/ap/bin/resetprop; do
              if command -v "${'$'}C" >/dev/null 2>&1 || [ -x "${'$'}C" ]; then RP="${'$'}C"; break; fi
            done
            if [ "${'$'}SQT" != "true" ] && [ -n "${'$'}RP" ]; then
              "${'$'}RP" -p persist.sqt.activated true 2>/dev/null || true
              sleep 1
              SQT=${'$'}(getprop persist.sqt.activated 2>/dev/null | tr -d '\r\n')
            fi
            [ "${'$'}SQT" = "true" ] || fail PREPARE_STOPPED_SQT
            echo SQT=true
            sync
            echo PREPARE_GOOD
        """.trimIndent()
        return RootShell.run(script, 240)
    }

    fun unlockToolsfv(
        backupDir: String,
        toolsMinPath: String,
        expectedToolsSha: String,
        expectedUefiSha: String,
        minBytes: Long,
        model: String,
        profile: S23Profile
    ): RootShell.Result {
        val minBlocks = minBytes / 4096L
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            T=${shq(toolsMinPath)}
            EXP_MODEL=${shq(model)}
            ABL_BUILD=${shq(profile.ablBuild)}
            EXP_UEFI=${shq(expectedUefiSha)}
            EXP_MIN=${shq(expectedToolsSha)}
            MIN_BYTES=$minBytes
            MIN_BLOCKS=$minBlocks
            fail() { echo "${'$'}1"; exit 2; }
            [ "${'$'}(id -u)" = "0" ] || fail UNLOCK_STOPPED_NO_ROOT
            [ "${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n' | cut -d/ -f1 | tr '[:lower:]' '[:upper:]')" = "${'$'}EXP_MODEL" ] || fail UNLOCK_STOPPED_MODEL
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r\n')
            [ "${'$'}LOCK" = "1" ] || fail UNLOCK_STOPPED_NOT_LOCKED
            DEVST=${'$'}(getprop ro.boot.vbmeta.device_state 2>/dev/null | tr -d '\r\n')
            [ "${'$'}DEVST" = "locked" ] || fail UNLOCK_STOPPED_NOT_LOCKED
            VBS=${'$'}(getprop ro.boot.verifiedbootstate 2>/dev/null | tr -d '\r\n' | tr '[:upper:]' '[:lower:]')
            [ "${'$'}VBS" != "orange" ] || fail UNLOCK_STOPPED_UNLOCKED
            BL=${'$'}(getprop ro.boot.bootloader 2>/dev/null | tr -d '\r\n')
            case "${'$'}BL" in *"${'$'}ABL_BUILD"*) ;; *) fail UNLOCK_STOPPED_BOOTLOADER;; esac
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) fail UNLOCK_STOPPED_BATTERY_UNKNOWN;; esac
            [ "${'$'}CAP" -ge 50 ] || fail UNLOCK_STOPPED_LOW_BATTERY
            for F in "${'$'}B/uefi.img" "${'$'}B/toolsfv.img" "${'$'}B/uefivarstore.img" "${'$'}B/param.img"; do
              [ -f "${'$'}F" ] || fail UNLOCK_STOPPED_NO_BACKUP
            done
            [ -f "${'$'}T" ] || fail UNLOCK_STOPPED_BAD_TOOLSFV
            [ "${'$'}(stat -c %s "${'$'}T" 2>/dev/null || wc -c < "${'$'}T")" = "${'$'}MIN_BYTES" ] || fail UNLOCK_STOPPED_BAD_TOOLSFV
            [ "${'$'}(sha256sum "${'$'}T" | cut -d' ' -f1)" = "${'$'}EXP_MIN" ] || fail UNLOCK_STOPPED_BAD_TOOLSFV
            UEFI_D=${'$'}(part_path uefi); part_check uefi "${'$'}UEFI_D" 1280 || fail UNLOCK_STOPPED_PARTITION
            TOOLSFV_D=${'$'}(part_path toolsfv); part_check toolsfv "${'$'}TOOLSFV_D" 512 || fail UNLOCK_STOPPED_PARTITION
            PARAM_D=${'$'}(part_path param); part_check param "${'$'}PARAM_D" 2560 || fail UNLOCK_STOPPED_PARTITION
            trap '' HUP INT TERM PIPE
            LIVE_UEFI=${'$'}(dd if="${'$'}UEFI_D" bs=4096 count=1280 2>/dev/null | sha256sum | cut -d' ' -f1)
            [ "${'$'}LIVE_UEFI" = "${'$'}EXP_UEFI" ] || fail UNLOCK_STOPPED_UEFI_NOT_PREPARED
            KHEX=${'$'}(dd if="${'$'}PARAM_D" bs=4096 skip=2304 count=1 2>/dev/null | od -An -tx1 -N4 | tr -d ' \n')
            [ "${'$'}KHEX" = "444d4944" ] || fail UNLOCK_STOPPED_KPARAM
            SQT=${'$'}(getprop persist.sqt.activated 2>/dev/null | tr -d '\r\n')
            [ "${'$'}SQT" = "true" ] || fail UNLOCK_STOPPED_SQT
            LIVE_TOOLS_PREFIX=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}MIN_BYTES" | sha256sum | cut -d' ' -f1)
            if [ "${'$'}LIVE_TOOLS_PREFIX" = "${'$'}EXP_MIN" ]; then
              echo UNLOCK_TOOLSFV_ALREADY
              echo UNLOCK_GOOD
              exit 0
            fi
            TAIL_BEFORE=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 skip="${'$'}MIN_BLOCKS" count=${'$'}(( 512 - MIN_BLOCKS )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            dd if="${'$'}T" of="${'$'}TOOLSFV_D" bs=4096 count="${'$'}MIN_BLOCKS" conv=notrunc,fsync 2>/dev/null || fail UNLOCK_STOPPED_TOOLSFV_WRITE
            sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
            RB_PREFIX=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}MIN_BYTES" | sha256sum | cut -d' ' -f1)
            TAIL_AFTER=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 skip="${'$'}MIN_BLOCKS" count=${'$'}(( 512 - MIN_BLOCKS )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            if [ "${'$'}RB_PREFIX" != "${'$'}EXP_MIN" ] || [ "${'$'}TAIL_AFTER" != "${'$'}TAIL_BEFORE" ]; then
              dd if="${'$'}B/toolsfv.img" of="${'$'}TOOLSFV_D" bs=4096 count=512 conv=notrunc,fsync 2>/dev/null || true
              sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
              RB2=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB2" = "${'$'}(sha256sum "${'$'}B/toolsfv.img" | cut -d' ' -f1)" ]; then echo UNLOCK_RESTORED_TOOLSFV; else echo UNLOCK_RESTORE_FAILED_TOOLSFV; fi
              fail UNLOCK_STOPPED_TOOLSFV_WRITE
            fi
            echo UNLOCK_TOOLSFV_WRITE_GOOD
            echo UNLOCK_GOOD
        """.trimIndent()
        return RootShell.run(script, 180)
    }

    fun dumpForLatch(backupDir: String, model: String, profile: S23Profile): RootShell.Result {
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            EXP_MODEL=${shq(model)}
            ABL_BUILD=${shq(profile.ablBuild)}
            cleanup() { rm -f "${'$'}B/param_latch_live.img" "${'$'}B/logfs_latch_live.img"; }
            fail() { echo "${'$'}1"; cleanup; exit 2; }
            [ "${'$'}(id -u)" = "0" ] || fail LATCH_STOPPED_NO_ROOT
            [ "${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n' | cut -d/ -f1 | tr '[:lower:]' '[:upper:]')" = "${'$'}EXP_MODEL" ] || fail LATCH_STOPPED_MODEL
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r\n')
            [ "${'$'}LOCK" = "1" ] || fail LATCH_STOPPED_NOT_LOCKED
            BL=${'$'}(getprop ro.boot.bootloader 2>/dev/null | tr -d '\r\n')
            case "${'$'}BL" in *"${'$'}ABL_BUILD"*) ;; *) fail LATCH_STOPPED_BOOTLOADER;; esac
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) fail LATCH_STOPPED_BATTERY_UNKNOWN;; esac
            [ "${'$'}CAP" -ge 50 ] || fail LATCH_STOPPED_LOW_BATTERY
            mkdir -p "${'$'}B" || fail LATCH_STOPPED_NO_BACKUP
            cleanup
            FREE=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            case "${'$'}FREE" in ''|*[!0-9]*) fail LATCH_STOPPED_SPACE_UNKNOWN;; esac
            [ "${'$'}FREE" -ge 160000 ] || fail LATCH_STOPPED_LOW_SPACE
            PARAM_D=${'$'}(part_path param); part_check param "${'$'}PARAM_D" 2560 || fail LATCH_STOPPED_PARTITION
            LOGFS_D=${'$'}(part_path logfs); part_check logfs "${'$'}LOGFS_D" 16384 || fail LATCH_STOPPED_PARTITION
            trap '' HUP INT TERM PIPE
            dd if="${'$'}PARAM_D" of="${'$'}B/param_latch_live.img" bs=4096 count=2560 2>/dev/null || fail LATCH_STOPPED_READ_PARAM
            dd if="${'$'}LOGFS_D" of="${'$'}B/logfs_latch_live.img" bs=4096 count=16384 2>/dev/null || fail LATCH_STOPPED_READ_LOGFS
            [ "${'$'}(stat -c %s "${'$'}B/param_latch_live.img" 2>/dev/null || wc -c < "${'$'}B/param_latch_live.img")" = "${'$'}(( 2560 * 4096 ))" ] || fail LATCH_STOPPED_READ_PARAM
            [ "${'$'}(stat -c %s "${'$'}B/logfs_latch_live.img" 2>/dev/null || wc -c < "${'$'}B/logfs_latch_live.img")" = "${'$'}(( 16384 * 4096 ))" ] || fail LATCH_STOPPED_READ_LOGFS
            chmod 644 "${'$'}B/param_latch_live.img" "${'$'}B/logfs_latch_live.img" 2>/dev/null || true
            echo LATCH_PARAM_SHA=${'$'}(sha256sum "${'$'}B/param_latch_live.img" | cut -d' ' -f1)
            echo LATCH_LOGFS_SHA=${'$'}(sha256sum "${'$'}B/logfs_latch_live.img" | cut -d' ' -f1)
            echo LATCH_DUMP_GOOD
        """.trimIndent()
        return RootShell.run(script, 180)
    }

    fun writeLatchBlocks(
        backupDir: String,
        paramBlocks: List<Pair<Int, File>>,
        logfsBlocks: List<Pair<Int, File>>,
        model: String,
        profile: S23Profile
    ): RootShell.Result {
        if (paramBlocks.isEmpty() && logfsBlocks.isEmpty()) {
            return RootShell.Result(true, 0, "LATCH_ALREADY_GOOD\nLATCH_GOOD\n")
        }
        val lines = StringBuilder()
        for ((idx, file) in paramBlocks) {
            lines.append("write_block param \"${'$'}PARAM_D\" $idx ${shq(file.absolutePath)} \"${'$'}B/param_before_latch.img\" || fail LATCH_STOPPED_WRITE\n")
        }
        for ((idx, file) in logfsBlocks) {
            lines.append("write_block logfs \"${'$'}LOGFS_D\" $idx ${shq(file.absolutePath)} \"${'$'}B/logfs_before_latch.img\" || fail LATCH_STOPPED_WRITE\n")
        }
        val rollbackLines = StringBuilder()
        for ((idx, _) in paramBlocks) {
            rollbackLines.append("rollback_block \"${'$'}PARAM_D\" $idx \"${'$'}B/param_before_latch.img\"\n")
        }
        for ((idx, _) in logfsBlocks) {
            rollbackLines.append("rollback_block \"${'$'}LOGFS_D\" $idx \"${'$'}B/logfs_before_latch.img\"\n")
        }
        val checkLines = StringBuilder()
        for ((idx, _) in paramBlocks) {
            checkLines.append("check_backup param \"${'$'}PARAM_D\" $idx \"${'$'}B/param_before_latch.img\" || fail LATCH_STOPPED_BACKUP_STALE\n")
        }
        for ((idx, _) in logfsBlocks) {
            checkLines.append("check_backup logfs \"${'$'}LOGFS_D\" $idx \"${'$'}B/logfs_before_latch.img\" || fail LATCH_STOPPED_BACKUP_STALE\n")
        }
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            EXP_MODEL=${shq(model)}
            ABL_BUILD=${shq(profile.ablBuild)}
            PARAM_BYTES=10485760
            LOGFS_BYTES=67108864
            WRITES_STARTED=0
            ROLLBACK_FAILED=0
            rollback_block() {
              D="${'$'}1"; IDX="${'$'}2"; BK="${'$'}3"
              WANT=${'$'}(dd if="${'$'}BK" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
              dd if="${'$'}BK" of="${'$'}D" bs=4096 skip="${'$'}IDX" seek="${'$'}IDX" count=1 conv=notrunc,fsync 2>/dev/null || ROLLBACK_FAILED=1
              sync
              GOT=${'$'}(dd if="${'$'}D" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ -z "${'$'}WANT" ] || [ "${'$'}GOT" != "${'$'}WANT" ]; then ROLLBACK_FAILED=1; fi
            }
            rollback() {
              if [ "${'$'}WRITES_STARTED" != "1" ]; then return 0; fi
              ROLLBACK_FAILED=0
              $rollbackLines
              sync
              if [ "${'$'}ROLLBACK_FAILED" = "0" ]; then echo LATCH_ROLLED_BACK; else echo LATCH_RESTORE_FAILED; fi
            }
            fail() { echo "${'$'}1"; rollback; exit 2; }
            [ "${'$'}(id -u)" = "0" ] || fail LATCH_STOPPED_NO_ROOT
            [ "${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n' | cut -d/ -f1 | tr '[:lower:]' '[:upper:]')" = "${'$'}EXP_MODEL" ] || fail LATCH_STOPPED_MODEL
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r\n')
            [ "${'$'}LOCK" = "1" ] || fail LATCH_STOPPED_NOT_LOCKED
            BL=${'$'}(getprop ro.boot.bootloader 2>/dev/null | tr -d '\r\n')
            case "${'$'}BL" in *"${'$'}ABL_BUILD"*) ;; *) fail LATCH_STOPPED_BOOTLOADER;; esac
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) fail LATCH_STOPPED_BATTERY_UNKNOWN;; esac
            [ "${'$'}CAP" -ge 50 ] || fail LATCH_STOPPED_LOW_BATTERY
            PARAM_D=${'$'}(part_path param); part_check param "${'$'}PARAM_D" 2560 || fail LATCH_STOPPED_PARTITION
            LOGFS_D=${'$'}(part_path logfs); part_check logfs "${'$'}LOGFS_D" 16384 || fail LATCH_STOPPED_PARTITION
            [ -f "${'$'}B/param_before_latch.img" ] || fail LATCH_STOPPED_NO_BACKUP
            [ -f "${'$'}B/logfs_before_latch.img" ] || fail LATCH_STOPPED_NO_BACKUP
            [ "${'$'}(stat -c %s "${'$'}B/param_before_latch.img" 2>/dev/null || wc -c < "${'$'}B/param_before_latch.img")" = "${'$'}PARAM_BYTES" ] || fail LATCH_STOPPED_BAD_BACKUP
            [ "${'$'}(stat -c %s "${'$'}B/logfs_before_latch.img" 2>/dev/null || wc -c < "${'$'}B/logfs_before_latch.img")" = "${'$'}LOGFS_BYTES" ] || fail LATCH_STOPPED_BAD_BACKUP
            trap '' HUP INT TERM PIPE
            check_backup() {
              P="${'$'}1"; D="${'$'}2"; IDX="${'$'}3"; BK="${'$'}4"
              WANT=${'$'}(dd if="${'$'}BK" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
              GOT=${'$'}(dd if="${'$'}D" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ -z "${'$'}WANT" ] || [ "${'$'}GOT" != "${'$'}WANT" ]; then
                echo "LATCH_STOPPED_BACKUP_STALE=${'$'}P:${'$'}IDX"
                return 1
              fi
              return 0
            }
            write_block() {
              P="${'$'}1"; D="${'$'}2"; IDX="${'$'}3"; F="${'$'}4"; BK="${'$'}5"
              [ -f "${'$'}F" ] || { echo "LATCH_STOPPED_BLOCK_FILE=${'$'}P:${'$'}IDX"; return 1; }
              [ "${'$'}(stat -c %s "${'$'}F" 2>/dev/null || wc -c < "${'$'}F")" = "4096" ] || { echo "LATCH_STOPPED_BLOCK_FILE=${'$'}P:${'$'}IDX"; return 1; }
              WANT=${'$'}(sha256sum "${'$'}F" | cut -d' ' -f1)
              dd if="${'$'}F" of="${'$'}D" bs=4096 seek="${'$'}IDX" count=1 conv=notrunc,fsync 2>/dev/null || { echo "LATCH_STOPPED_WRITE=${'$'}P:${'$'}IDX"; return 1; }
              sync
              RB=${'$'}(dd if="${'$'}D" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB" != "${'$'}WANT" ]; then
                dd if="${'$'}BK" of="${'$'}D" bs=4096 skip="${'$'}IDX" seek="${'$'}IDX" count=1 conv=notrunc,fsync 2>/dev/null || true
                sync
                RB2=${'$'}(dd if="${'$'}D" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
                ORIG=${'$'}(dd if="${'$'}BK" bs=4096 skip="${'$'}IDX" count=1 2>/dev/null | sha256sum | cut -d' ' -f1)
                if [ "${'$'}RB2" = "${'$'}ORIG" ]; then echo "LATCH_RESTORED=${'$'}P:${'$'}IDX"; else echo "LATCH_RESTORE_FAILED=${'$'}P:${'$'}IDX"; fi
                echo "LATCH_STOPPED_VERIFY=${'$'}P:${'$'}IDX"
                return 1
              fi
              echo "LATCH_BLOCK_GOOD=${'$'}P:${'$'}IDX"
              return 0
            }
            $checkLines
            WRITES_STARTED=1
            $lines
            sync
            echo LATCH_GOOD
        """.trimIndent()
        return RootShell.run(script, 120)
    }

    fun restoreFull(
        backupDir: String,
        toolsFullPath: String,
        expectedFullSha: String,
        fullBytes: Long,
        model: String
    ): RootShell.Result {
        val fullBlocks = fullBytes / 4096L
        val script = """
            $PART_RESOLVE
            B=${shq(backupDir)}
            F=${shq(toolsFullPath)}
            EXP_MODEL=${shq(model)}
            EXP_FULL=${shq(expectedFullSha)}
            FULL_BYTES=$fullBytes
            FULL_BLOCKS=$fullBlocks
            fail() { echo "${'$'}1"; exit 2; }
            [ "${'$'}(id -u)" = "0" ] || fail FULL_STOPPED_NO_ROOT
            [ "${'$'}(getprop ro.product.model 2>/dev/null | tr -d '\r\n' | cut -d/ -f1 | tr '[:lower:]' '[:upper:]')" = "${'$'}EXP_MODEL" ] || fail FULL_STOPPED_MODEL
            LOCK=${'$'}(getprop ro.boot.flash.locked 2>/dev/null | tr -d '\r\n')
            [ "${'$'}LOCK" = "0" ] || fail FULL_STOPPED_NOT_UNLOCKED
            DEVST=${'$'}(getprop ro.boot.vbmeta.device_state 2>/dev/null | tr -d '\r\n')
            [ "${'$'}DEVST" = "unlocked" ] || fail FULL_STOPPED_NOT_UNLOCKED
            CAP=${'$'}(cat /sys/class/power_supply/battery/capacity 2>/dev/null || echo -1)
            case "${'$'}CAP" in ''|*[!0-9]*) fail FULL_STOPPED_BATTERY_UNKNOWN;; esac
            [ "${'$'}CAP" -ge 50 ] || fail FULL_STOPPED_LOW_BATTERY
            [ -f "${'$'}F" ] || fail FULL_STOPPED_BAD_TOOLSFV
            [ "${'$'}(stat -c %s "${'$'}F" 2>/dev/null || wc -c < "${'$'}F")" = "${'$'}FULL_BYTES" ] || fail FULL_STOPPED_BAD_TOOLSFV
            [ "${'$'}(sha256sum "${'$'}F" | cut -d' ' -f1)" = "${'$'}EXP_FULL" ] || fail FULL_STOPPED_BAD_TOOLSFV
            TOOLSFV_D=${'$'}(part_path toolsfv); part_check toolsfv "${'$'}TOOLSFV_D" 512 || fail FULL_STOPPED_PARTITION
            PARAM_D=${'$'}(part_path param); part_check param "${'$'}PARAM_D" 2560 || fail FULL_STOPPED_PARTITION
            BN=${'$'}(dd if="${'$'}PARAM_D" bs=4 count=1 2>/dev/null | od -An -tu4 | tr -d ' \n')
            [ "${'$'}BN" = "0" ] || fail FULL_STOPPED_PARAM_BOOTING
            mkdir -p "${'$'}B" || fail FULL_STOPPED_NO_BACKUP
            FREE=${'$'}(df -Pk "${'$'}B" 2>/dev/null | awk 'NR==2 {print ${'$'}4}')
            case "${'$'}FREE" in ''|*[!0-9]*) fail FULL_STOPPED_SPACE_UNKNOWN;; esac
            [ "${'$'}FREE" -ge 10000 ] || fail FULL_STOPPED_LOW_SPACE
            trap '' HUP INT TERM PIPE
            LIVE_PREFIX=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}FULL_BYTES" | sha256sum | cut -d' ' -f1)
            if [ "${'$'}LIVE_PREFIX" = "${'$'}EXP_FULL" ]; then
              echo FULL_ALREADY_GOOD
              echo FULL_GOOD
              exit 0
            fi
            dd if="${'$'}TOOLSFV_D" of="${'$'}B/toolsfv_before_full.img" bs=4096 count=512 2>/dev/null || fail FULL_STOPPED_BACKUP_CURRENT
            [ "${'$'}(stat -c %s "${'$'}B/toolsfv_before_full.img" 2>/dev/null || wc -c < "${'$'}B/toolsfv_before_full.img")" = "${'$'}(( 512 * 4096 ))" ] || fail FULL_STOPPED_BACKUP_CURRENT
            chmod 644 "${'$'}B/toolsfv_before_full.img" 2>/dev/null || true
            TAIL_BEFORE=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 skip="${'$'}FULL_BLOCKS" count=${'$'}(( 512 - FULL_BLOCKS )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            dd if="${'$'}F" of="${'$'}TOOLSFV_D" bs=4096 count="${'$'}FULL_BLOCKS" conv=notrunc,fsync 2>/dev/null || fail FULL_STOPPED_WRITE
            sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
            RB_PREFIX=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | head -c "${'$'}FULL_BYTES" | sha256sum | cut -d' ' -f1)
            TAIL_AFTER=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 skip="${'$'}FULL_BLOCKS" count=${'$'}(( 512 - FULL_BLOCKS )) 2>/dev/null | sha256sum | cut -d' ' -f1)
            if [ "${'$'}RB_PREFIX" != "${'$'}EXP_FULL" ] || [ "${'$'}TAIL_AFTER" != "${'$'}TAIL_BEFORE" ]; then
              dd if="${'$'}B/toolsfv_before_full.img" of="${'$'}TOOLSFV_D" bs=4096 count=512 conv=notrunc,fsync 2>/dev/null || true
              sync; (echo 3 > /proc/sys/vm/drop_caches) 2>/dev/null || true
              RB2=${'$'}(dd if="${'$'}TOOLSFV_D" bs=4096 count=512 2>/dev/null | sha256sum | cut -d' ' -f1)
              if [ "${'$'}RB2" = "${'$'}(sha256sum "${'$'}B/toolsfv_before_full.img" | cut -d' ' -f1)" ]; then echo FULL_RESTORED; else echo FULL_RESTORE_FAILED; fi
              fail FULL_STOPPED_WRITE
            fi
            echo FULL_WRITE_GOOD
            echo FULL_GOOD
        """.trimIndent()
        return RootShell.run(script, 180)
    }

    fun rebootUserQuefiQuest(): RootShell.Result =
        RootShell.run("sync; (svc power reboot user_quefi_quest || reboot user_quefi_quest) 2>/dev/null", 20)

    fun rebootNormal(): RootShell.Result =
        RootShell.run("sync; (svc power reboot || reboot) 2>/dev/null", 20)
}
