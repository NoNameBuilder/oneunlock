# OneUnlock

One UI–style Android app ([oneui-design](https://github.com/tribalfs/oneui-design)) that unlocks the bootloader of Qualcomm Samsung Galaxy phones via the **toolsfv** method ([rabaimor/s24u-unlock](https://github.com/rabaimor/s24u-unlock), [keyarr/oems24-audit](https://github.com/keyarr/oems24-audit/issues/10), CVE-2026-25302).

It detects the phone, verifies the imported BL package's QcomBds `toolsfv` load path, builds a One UI 7 donor payload or a pinned patched LinuxLoader, and walks the unlock with 16 hard safety gates. S23-style bootloaders without the `QuestLoadDebugToolsFv` load path use a separate S23 chain panel: it builds a CXGA/BWKC UEFI image, a custom toolsfv with the DYI3 LinuxLoader and bundled DXE driver, and a patched `uefivarstore`, backs up every touched partition, installs the `quest_param` latch, and restores the full toolsfv after unlock. It can also show whether the phone is on original stock firmware, export/import the `toolsfv` + OEM unlock/FRP partition backup as a manifest-checked zip, and re-lock after an unlock.

**Download:** [latest APK](https://github.com/NoNameBuilder/oneunlock/releases/latest) (debug-signed; sideload it).

> **Warning:** Use at your own risk. Unlocking can brick the phone, wipe all data, void the warranty and trip Knox. **We are not responsible for any bricks or damage.** Only unlock hardware you own.

## Usage

1. Install and open the app on the phone; grant root (temporary root must be re-obtained after each reboot).
2. **Device** — check the verdict, firmware status and detected details.
3. **Unlock** — import a full BL package (`BL_*.tar.md5` or zip) for your exact model. The app reads `abl.elf` and `uefi.elf` from it and refuses to build unless QcomBds has the `QuestLoadDebugToolsFv` → `MountDesiredFVFromPartition` path, the boot-log xref and a boot-path call. SM-S928B: `S928BXXS4BYH2` builds the pinned donor payload; `S928BXXU5DZDP` builds the experimental patched loader. SM-F956B: `F956BXXU2BYGB`. Nothing is downloaded automatically. Unpinned/generic donors show a warning, including when the BL matches your current build; they use the fixed reference FFS GUID and reject non-One UI 7 BL packages (including One UI 8.0 2025 builds and 2026+ builds) because the unlock screen was removed in One UI 8. The donor build is saved and shown with the payload; legacy generic payloads without donor metadata are discarded so an old payload must be rebuilt. Optionally run the dry-run plan and share diagnostics; diagnostics also reads the live `uefi` partition (root) and reports whether the current bootloader still has the QcomBds toolsfv load path.
4. Follow the 5 steps: Payload → Prepare (root + OEM switch) → Backup → Write → Unlock & verify. **Next** stays locked until the current step is completed. Step 3 can export or import the backup zip and copy the backup checksum; step 4 has shortcuts to security and software-update settings; step 5 shows the post-unlock warning and stock-restore guidance.
5. On Galaxy S23 (`SM-S911B`, `SM-S916B`, `SM-S918B`) the Unlock tab shows the **S23 unlock chain** panel instead:
   - Import the older signed UEFI BL package (`S918BXXS6CXGA` for S918B, `S911BXXS6CXGA` for S911B, `S916BXXS3BWKC` for S916B) and the DYI3 ABL BL package (`S918BXXS8DYI3`, `S911BXXS8DYI3`, `S916BXXS8DYI3`). The app builds and hash-verifies the 5 MiB UEFI image, minimal/full toolsfv images, and the patched `uefivarstore` from the live dump.
   - Run S23 checks, back up `uefi`, `toolsfv`, `uefivarstore`, `persistent`, `devinfo`, `misc`, `param`, `abl` and `logfs`, then write UEFI + toolsfv + uefivarstore + Kparam and reboot with `user_quefi_quest`.
   - After the phone boots DYI3 while still locked, install the `quest_param` latch (patches `param` and `logfs`), reboot normally, enable OEM unlocking in Developer options, and enter Device Unlock Mode (power off, hold Vol Up + Vol Down while connecting USB).
   - After the wipe/unlock, re-import the two BL packages if the app data was erased and restore the full toolsfv so Download/Odin mode works again. S23 backup export/import creates a manifest-checked zip of all nine partition images (plus latch backups when present).
6. Never flash a Samsung `BL` file afterwards, never overwrite `toolsfv`, and never take an OTA. After unlock, restore a stock ROM with Odin/odin4 `AP` + `CP` + `CSC`/`HOME_CSC` only. While the S23 chain is active, do not flash stock `uefi`, `abl`, `toolsfv`, `uefivarstore`, `persistent`, `param` or `logfs`.

After unlock, **Re-lock bootloader** appears on the final step: it restores the original `toolsfv` backup and reboots into the stock bootloader (root required; may wipe data; fallback is a full stock Odin flash). Re-locking needs a root shell, so re-root first if root was lost.

## Support

| Device | Status |
|---|---|
| Galaxy S24 Ultra `SM-S928B` | **Confirmed** — pinned `S928BXXS4BYH2` donor profile. Binary 5–6 supported; ≤4 gets the easier One UI 7 downgrade path; 7+ blocked. Also has an **experimental patched-loader profile** for `S928BXXU5DZDP` (not hardware-tested; see below). |
| Galaxy Z Fold 6 `SM-F956B` | **Confirmed** — pinned profile. |
| S24U / S24 / S24+ Snapdragon (`U/U1/W/0/N`) | High-confidence candidate on UNPATCHED builds; expert mode. |
| Z Fold 6 / Z Flip 6 other variants (`U/U1/W/0/N`) | High-confidence candidate on UNPATCHED builds; expert mode. |
| S25 / S25+ / S25 Ultra / S25 Edge (Snapdragon) | Likely candidate on older UNPATCHED builds; late builds patched. |
| S23 FE `SM-S711U/U1/W` | Likely candidate, unscanned. |
| Galaxy S23 Ultra `SM-S918B` | **S23 chain profile** — `S918BXXS6CXGA` UEFI + `S918BXXS8DYI3` ABL. The method is hardware-confirmed on one `S918BXXSAFZF5` phone by [notawhoree/S23-oem-unlock](https://github.com/notawhoree/S23-oem-unlock); this app port is not hardware-tested. The app requires the tested F5 bootloader for S918B and backs up every touched partition first. |
| Galaxy S23 / S23+ `SM-S911B` / `SM-S916B` | **Experimental S23 chain** — `S911BXXS6CXGA`/`S911BXXS8DYI3` and `S916BXXS3BWKC`/`S916BXXS8DYI3` profiles ported from the S918B method. Not hardware-tested; the app warns and backs up every partition first. |
| Other S23 variants (`SM-S911U/U1/W/0/N`, `SM-S916U/U1/W/0/N`, `SM-S918U/U1/W/0/N`, `SM-S9110/SM-S9160/SM-S9180`) | Ruled out — no pinned S23 chain profile. |
| S22, S21, Fold/Flip 3–5 (Snapdragon) | Ruled out — no `QuestLoadDebugToolsFv` load path. |
| Z Fold 7 / Z Flip 7 (Snapdragon 8 Elite) | No donor loader — shipped on One UI 8 with no One UI 7 bootloader. |
| S26 series Snapdragon | No donor loader — shipped on One UI 8.5. |
| Exynos / MediaTek models (incl. FE, S24/S24+/S26 Exynos) | Not applicable — no Qualcomm `toolsfv` stage. |
| Unknown Qualcomm Samsung with `toolsfv` | Universal mode — build from a One UI 7 ABL for the exact model. Warns when the donor matches the current build. |

Builds patched for CVE-2026-25302 are refused outright, as are December 2026+ security patches and builds dated December 2026 or later. The verdict uses the device's actual security patch (`ro.build.version.security_patch`, with system/vendor/boot and `Build.VERSION.SECURITY_PATCH` fallbacks) and build date — One UI 9 alone is **not** treated as December 2026. The detected patch is shown on the Device page and in diagnostics.

Cross-model donor flashing is not supported: Qualcomm secure boot binds the bootloader to the device, so every BL package must match the detected model. There is no experimental cross-device mode.

### Patched loader (experimental)

For `S928BXXU5DZDP` on SM-S928B, the app can patch the LinuxLoader PE inside the imported DZDP BL package: the OEM policy stub at PE offset `0xa141c` changes `e0 03 1f 2a` (`mov w0, wzr`) to `20 00 80 52` (`mov w0, #1`) so the official unlock flow is entered. Every layer is pinned and re-verified: ABL ELF `PT_LOAD`/outer FV, LZMA inner FV, LinuxLoader PE and `.text` bounds, exact patched PE/inner FV/output SHA-256, and an output reparse + decompress round-trip. Output is 741,376 bytes, sha256 `6c1d060297bc822a3709b51f1da3e065360b8616099f5307bb7424f821693d4d`. **Not tested on hardware** — the donor profile is the conservative path.

## Safety

- Use at your own risk: unlocking can brick the phone, wipe data, void the warranty and trip Knox. We are not responsible for any bricks or damage.
- 16 gates run before writing and again right before the `dd`: verdict, root, required root tools, battery 20% or higher, payload on disk + pinned profile hash/size, FV/FFS structure, verified BL package load path, a named, writable `toolsfv` block device of the right size and distinct from all other partitions, OEM unlock byte `01` in the persistent data block named by `ro.frp.pst` (`frp` on S25, `persistent` on S24U/Fold6). Partition paths are resolved dynamically (`ro.frp.pst` and `/dev/block/by-name`, `/dev/block/bootdevice/by-name`, platform `by-name` fallbacks) instead of assuming one fixed path, two matching full-size backups, free space, the user-confirmed security checklist (data backed up, accounts removed, screen lock None, Auto Blocker off including automatic re-enable, Knox Guard Completed, pending updates cleared), explicitly locked bootloader (`ro.boot.flash.locked=1`), and original stock firmware (release-keys, `user`, enforcing verity, green verified boot, parsed build with bootloader matching build PDA).
- Write is idempotent, keeps the screen on, checks the untouched tail before/after, reads back the prefix, and auto-restores + verifies on mismatch. The write is bound to the exact block-device path and size validated in the preflight/recheck, and the write confirmation shows that target. Restore requires the backup size to equal the `toolsfv` partition and verifies its readback.
- A backup only reports success after its SHA-256 and size match the live `toolsfv` partition, and that verified SHA-256 is stored and required again on write, restore and re-lock. A backup left by an older app version must be re-verified with **Backup** before writing. Backup export/import uses a zip with `manifest.txt` (`version=1`, SHA-256, size and optional `persistent_sha256`); import requires the manifest and matching checksums, 512-byte alignment, the expected `toolsfv` size, and refuses to replace an existing backup with a different stored checksum. Export refuses a backup whose file no longer matches its stored checksum. Backup refreshes the `/data/local/tmp` secondary copy, and import refreshes it when root is available. Payloads are bound to the detected model and rechecked against the pinned profile hash/size; donor packages are checked by model and pinned build; a generic BL package must carry a matching `BL_<model/build>` name and be from One UI 7 (One UI 8+ donors are rejected); FV/FFS marker (`0xAA`) and type (`0x0B`) are enforced; backups live in internal app storage with atomic saves.
- S23 chain writes are gated separately: model profile, root, required root tools, battery 50% or higher, all nine partition devices named/writable/right-sized, built image hashes, full 9-partition backup matching live partitions, tested S918B F5 bootloader (or experimental warning), Kparam `DMID`/`persist.sqt.activated=true` for the unlock step, user acknowledgement, and exact target image hashes. Every write reads back and verifies; toolsfv writes preserve the untouched tail and restore the stock backup on mismatch. The latch patcher validates `param` and `logfs` geometry, rejects unexpected diffs, saves `param_before_latch.img`/`logfs_before_latch.img`, verifies the before-latch files have the full partition sizes and match every block being written, and rolls back all blocks touched in that run on failure. S23 backup import rejects wrong-sized latch backups and removes stale latch backups not present in the archive; latch staging cleans up partial dumps.
- A crash log is saved on the next launch and can be shared with diagnostics.

## Build

Requires JDK 17+, Android SDK platform 37, and a GitHub token with `read:packages` (`./build.sh` gets it from `gh`).

```bash
./build.sh :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk (~3.2 MB, R8)
./build.sh :app:testDebugUnitTest    # 110 JVM tests
./build.sh :app:lintRelease
```

Optional local fixtures (not redistributed; tests skip when absent): `app/src/test/resources/abl-byda.elf` (One UI 7 donor), `abl-dzdp.img` (DZDP ABL) and `qcombds-dxe-core.bin` (DXE core FV) for the payload-builder, patcher and load-path analyzer tests.

## Credits

Method: **rabaimor** (s24u-unlock, CC-BY-4.0), **keyarr** (oems24-audit), **plomens / getyahrootback.com** (Fold 6 + offline scans). S23 chain method and DXE driver source: **Notawhoree** ([S23-oem-unlock](https://github.com/notawhoree/S23-oem-unlock)). UI: **tribalfs** (oneui-design, MIT). App code: MIT; repacking is a Kotlin port of `make-file.py`; S23 image building is a Kotlin port of the S23-oem-unlock build script. Samsung firmware files are not included.
