# OneUnlock

One UI–style Android app ([oneui-design](https://github.com/tribalfs/oneui-design)) for the Qualcomm Samsung **toolsfv** bootloader unlock ([rabaimor/s24u-unlock](https://github.com/rabaimor/s24u-unlock), [keyarr/oems24-audit](https://github.com/keyarr/oems24-audit/issues/10), CVE-2026-25302).

It verifies the imported BL package's QcomBds load path, builds a One UI 7 donor payload or pinned patched loader, backs up/restores partitions, runs 16 safety gates, and includes an S23 chain panel and re-lock flow.

**Download:** [latest APK](https://github.com/NoNameBuilder/oneunlock/releases/latest) (debug-signed).

> **Warning:** Use at your own risk. Unlocking can brick the phone, wipe all data, void the warranty and trip Knox. Only unlock hardware you own.

## Usage

1. Install, open, and grant root (temporary root must be re-obtained after reboot).
2. **Device** — check verdict, firmware status, and detected details.
3. **Unlock** — import a full `BL_*.tar.md5` (or zip) for the exact model. The app checks `abl.elf`/`uefi.elf` for the QcomBds `QuestLoadDebugToolsFv` → `MountDesiredFVFromPartition` path and refuses patched builds. Pinned donors: `SM-S928B` `S928BXXS4BYH2`, `SM-F956B` `F956BXXU2BYGB`; experimental `SM-S928B` patched loader `S928BXXU5DZDP`. Generic donors use the fixed reference FFS GUID, must be One UI 7 (One UI 8+ rejected), and are saved with their donor build; old generic payloads without donor metadata are discarded. Diagnostics also reads the live `uefi` partition with root and reports the current bootloader's load-path status.
4. Follow **Payload → Prepare → Backup → Write → Unlock & verify**. **Next** unlocks only when the current step completes. Backup can be exported/imported as a manifest-checked zip; Step 5 covers post-unlock and stock restore.
5. **Galaxy S23** (`SM-S911B`/`SM-S916B`/`SM-S918B`) uses the S23 chain panel: import the CXGA/BWKC UEFI BL and DYI3 ABL packages, back up the nine touched partitions, write UEFI + toolsfv + uefivarstore + Kparam, install the `quest_param` latch, unlock, then restore the full toolsfv. The S23 profiles are not hardware-tested here.
6. Never flash a Samsung `BL` after unlock, never take an OTA, and while the S23 chain is active do not flash stock `uefi`, `abl`, `toolsfv`, `uefivarstore`, `persistent`, `param` or `logfs`. Restore stock with Odin/odin4 `AP` + `CP` + `CSC`/`HOME_CSC` only.

**Re-lock:** the final step restores the original `toolsfv` backup and reboots to the stock bootloader (root required; may wipe data).

## Support

| Device | Status |
|---|---|
| SM-S928B (S24 Ultra) | **Confirmed** — `S928BXXS4BYH2`; binary 5–6, ≤4 downgrade path, 7+ blocked; experimental `S928BXXU5DZDP` patched loader. |
| SM-F956B (Z Fold 6) | **Confirmed** — `F956BXXU2BYGB`. |
| S24/S24+ Snapdragon, Fold6/Flip6 variants, S25 family Snapdragon | Candidate on UNPATCHED builds; expert mode. |
| SM-S918B (S23 Ultra) | **S23 chain** — `S918BXXS6CXGA` UEFI + `S918BXXS8DYI3` ABL; upstream confirmed, app port untested. |
| SM-S911B / SM-S916B (S23/S23+) | **Experimental S23 chain** — `S911BXXS6CXGA`/`S916BXXS3BWKC` + DYI3; untested. |
| Other S23 variants, S22/S21/Fold3–5 | Ruled out. |
| Fold7/Flip7, S26, Exynos/MediaTek | No donor loader / not applicable. |
| Unknown Qualcomm Samsung with toolsfv | Universal mode — One UI 7 ABL for the exact model. |

Builds patched for CVE-2026-25302 and December 2026+ security patches/builds are refused. Cross-model donor flashing is not supported.

### Patched loader (experimental)

For `S928BXXU5DZDP` on SM-S928B, patches LinuxLoader PE at `0xa141c` (`mov w0, wzr` → `mov w0, #1`) and re-verifies every layer. Output: 741,376 bytes, sha256 `6c1d060297bc822a3709b51f1da3e065360b8616099f5307bb7424f821693d4d`. Not hardware-tested.

## Safety

- 16 gates run before write and again before `dd`: verdict, root/tools, battery ≥20%, payload hash/size and FV/FFS structure, donor load path, valid writable toolsfv distinct from other partitions, OEM byte `01` (`ro.frp.pst`; `frp` on S25, `persistent` on S24U/Fold6), matching full-size backups, free space, security checklist, locked bootloader, and original stock firmware.
- Writes are idempotent, preserve the untouched tail, read back twice, and auto-restore on mismatch. Backups require matching SHA-256/size; export/import uses a manifest-checked zip; backups live in internal app storage.
- S23 writes have separate gates (battery ≥50%, nine partitions, image hashes, full backup, tested bootloader or warning) and latch rollback on failure. Crash logs are saved for diagnostics.

## Build

Requires JDK 17+, Android SDK platform 37, and a GitHub token with `read:packages` (`./build.sh` gets it from `gh`).

```bash
./build.sh :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk (~3.2 MB, R8)
./build.sh :app:testDebugUnitTest    # 110 JVM tests
./build.sh :app:lintRelease
```

Optional local fixtures (not redistributed; tests skip when absent): `abl-byda.elf`, `abl-dzdp.img`, `qcombds-dxe-core.bin`.

## Credits

Method: **rabaimor** (s24u-unlock, CC-BY-4.0), **keyarr** (oems24-audit), **plomens / getyahrootback.com** (Fold 6 + offline scans). S23 method/DXE source: **Notawhoree** ([S23-oem-unlock](https://github.com/notawhoree/S23-oem-unlock)). UI: **tribalfs** (oneui-design, MIT). App code: MIT; repacking is a Kotlin port of `make-file.py`; S23 image building is a Kotlin port of the S23-oem-unlock script. Samsung firmware files are not included.
