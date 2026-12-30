# OneUnlock

One UI–style Android app ([oneui-design](https://github.com/tribalfs/oneui-design)) that unlocks the bootloader of Qualcomm Samsung Galaxy phones via the **toolsfv** method ([rabaimor/s24u-unlock](https://github.com/rabaimor/s24u-unlock), [keyarr/oems24-audit](https://github.com/keyarr/oems24-audit/issues/10), CVE-2026-25302).

It detects the phone, builds a One UI 7 bootloader payload from a BL package you import for that exact model, and walks the unlock with hard safety gates. It can also show whether the phone is on original stock firmware and re-lock after an unlock.

**Download:** [latest APK](https://github.com/NoNameBuilder/oneunlock/releases/latest) (debug-signed; sideload it).

> **Warning:** Use at your own risk. Unlocking can brick the phone, wipe all data, void the warranty and trip Knox. **We are not responsible for any bricks or damage.** Only unlock hardware you own.

## Usage

1. Install and open the app on the phone; grant root (temporary root must be re-obtained after each reboot).
2. **Device** — check the verdict, firmware status and detected details.
3. **Unlock** — import a One UI 7 BL package for your exact model (SM-S928B: `S928BXXS4BYH2`; SM-F956B: `F956BXXU2BYGB`). Nothing is downloaded automatically. Optionally run the dry-run plan and share diagnostics.
4. Follow the 5 steps: Payload → Prepare (root + OEM switch) → Backup → Write → Unlock & verify. **Next** stays locked until the current step is completed.
5. Never flash a Samsung `BL` file afterwards, never overwrite `toolsfv`, and never take an OTA.

After unlock, **Re-lock bootloader** appears on the final step: it restores the original `toolsfv` backup and reboots into the stock bootloader (root required; may wipe data; fallback is a full stock Odin flash). Re-locking needs a root shell, so re-root first if root was lost.

## Support

| Device | Status |
|---|---|
| Galaxy S24 Ultra `SM-S928B` | **Confirmed** — pinned profile. Binary 5–6 supported; ≤4 gets the easier One UI 7 downgrade path; 7+ blocked. |
| Galaxy Z Fold 6 `SM-F956B` | **Confirmed** — pinned profile. |
| S24U / S24 / S24+ Snapdragon (`U/U1/W/0/N`) | High-confidence candidate on UNPATCHED builds; expert mode. |
| Z Fold 6 / Z Flip 6 other variants (`U/U1/W/0/N`) | High-confidence candidate on UNPATCHED builds; expert mode. |
| S25 / S25+ / S25 Ultra / S25 Edge (Snapdragon) | Likely candidate on older UNPATCHED builds; late builds patched. |
| S23 FE `SM-S711U/U1/W` | Likely candidate, unscanned. |
| S23, S22, S21, Fold/Flip 3–5 (Snapdragon) | Ruled out — no `QuestLoadDebugToolsFv` load path. |
| Z Fold 7 / Z Flip 7 (Snapdragon 8 Elite) | Experimental — shipped on One UI 8 with no One UI 7 bootloader; a user-reported Fold 7 unlock used v1.0.1 universal mode with an older Snapdragon donor. Expert mode, cross-model donor at your own risk; not independently verified. |
| S26 series Snapdragon | No donor loader — shipped on One UI 8.5. |
| Exynos / MediaTek models (incl. FE, S24/S24+/S26 Exynos) | Not applicable — no Qualcomm `toolsfv` stage. |
| Unknown Qualcomm Samsung with `toolsfv` | Universal mode — build from a One UI 7 ABL for the exact model. |

Builds patched for CVE-2026-25302 are refused outright, as are December 2026+ security patches, builds dated December 2026 or later, and One UI 9+.

## Safety

- Use at your own risk: unlocking can brick the phone, wipe data, void the warranty and trip Knox. We are not responsible for any bricks or damage.
- 17 gates run before writing and again right before the `dd`: verdict, root, tools, battery ≥ 25%, temperature ≤ 45 °C, pinned payload hash + structure, 2 MiB `toolsfv` target distinct from all other partitions, OEM byte `01`, two matching backups, free space, no pending OTA, acknowledgement, locked bootloader, and original stock firmware (release-keys, `user`, enforcing verity, green verified boot, bootloader matching build PDA).
- Write is idempotent, keeps the screen on, checks the untouched tail before/after, reads back the prefix, and auto-restores + verifies on mismatch. Restore verifies its readback.
- Payloads are bound to the detected model; donor packages are checked by model and pinned build; backups live in internal app storage with atomic saves.
- A crash log is saved on the next launch and can be shared with diagnostics.

## Build

Requires JDK 17+, Android SDK platform 37, and a GitHub token with `read:packages` (`./build.sh` gets it from `gh`).

```bash
./build.sh :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk (~3.2 MB, R8)
./build.sh :app:testDebugUnitTest    # 58 JVM tests
./build.sh :app:lintRelease
```

Optional: copy a real One UI 7 `abl.elf` to `app/src/test/resources/abl-byda.elf` to run the payload-builder tests against real Samsung ABL code (otherwise those tests skip).

## Credits

Method: **rabaimor** (s24u-unlock, CC-BY-4.0), **keyarr** (oems24-audit), **plomens / getyahrootback.com** (Fold 6 + offline scans). UI: **tribalfs** (oneui-design, MIT). App code: MIT; repacking is a Kotlin port of `make-file.py`. Samsung firmware files are not included.
