# OneUnlock

A One UI–designed Android app (built with [tribalfs/oneui-design](https://github.com/tribalfs/oneui-design)) that walks a Qualcomm Samsung Galaxy through the **toolsfv bootloader unlock** — the method published by [rabaimor/s24u-unlock](https://github.com/rabaimor/s24u-unlock) and audited by [keyarr/oems24-audit](https://github.com/keyarr/oems24-audit/issues/10) (CVE-2026-25302).

First-release target families: **Galaxy S23, S24, S25 and S26**, plus **universal / expert mode** for any other Qualcomm Samsung that has the `toolsfv` debug-FV boot path.

## What the app does

| Tab | What it does |
|---|---|
| **Device** | Reads model, codename, SoC, One UI/Android version, build, binary bit, bootloader, lock state, root, battery, `toolsfv` partition size, persistent OEM byte and pending OTA. Matches them against an embedded database of models and 40+ offline bootloader scans, and shows a verdict: `CONFIRMED`, `CANDIDATE`, `UNIVERSAL MODE`, `PATCHED`, `RULED OUT`, `NO DONOR LOADER`, `NOT APPLICABLE` or `UNLOCKED`. |
| **Payload** | Builds the repacked `toolsfv` image from Samsung's own One UI 7 `abl.elf` — accepts raw `abl.elf`, `abl.elf.lz4`, `BL_*.tar.md5`, or the Samsung firmware `.zip`. The repacker is a Kotlin port of `make-file.py`: trims the outer firmware volume to the content it needs, assigns a fresh FFS GUID, fixes both checksums, pads with `0xFF`, leaves the packed LZMA payload and `LinuxLoader` byte-for-byte Samsung's. For the confirmed **SM-S928B** profile the input ABL, outer volume and output file are all pinned by SHA-256 and the output must be the exact 741,376-byte file that ran on hardware. |
| **Unlock** | Guided six-step flow: root check → `resetprop` OEM-unlock switch → partition backup → verified write → Download-mode key sequence → post-unlock verification. Includes a hard **preflight gate** and restore. |
| **Guide** | Safety warnings, the S23–S26 support matrix, how the method works, and credits. |

## Safety design

The write to `toolsfv` is the one step that can hard-brick a phone, so the app fails closed everywhere:

- **11 preflight gates, none skippable**: device verdict allows writing, root `uid=0`, battery ≥ 50 %, payload on disk matches its saved SHA-256 and is bound to this exact model, payload is the pinned verified hash for confirmed profiles, `toolsfv` is a block device of the right size (exactly 2 MiB for SM-S928B), OEM unlocking byte `0x7FFFF` of `persistent` is `01` (and `persistent_data_block` does not say false), backup exists and matches the live `toolsfv` partition hash, no pending OTA in `/data/ota_package`, explicit user acknowledgement (data backed up, accounts removed, screen lock None, Auto Blocker off), bootloader still locked.
- **Re-checked at write time**: after typing `WRITE` in the confirmation dialog, the app re-detects the device and re-runs every preflight check from scratch; any red item aborts before a single byte is written.
- **Hardened write script**: refuses non-root, non-block target, too-small partition, changed payload hash, missing backup or stale backup; is idempotent (`WRITE NOT NEEDED`); hashes the untouched tail before and after; reads back the written prefix and checks SHA-256; on any mismatch it restores the backup and verifies the restore. The write runs with `conv=notrunc,fsync` and `sync`.
- **Restore** writes the backup back and verifies its SHA-256 before reporting `RESTORE GOOD`.
- **No Samsung binaries in the repo or APK.** The app only processes a firmware file you supply; the optional JVM test fixture is gitignored.

## Support matrix (first release)

| Family | Models | Status |
|---|---|---|
| **S24 Ultra** | SM-S928B | **CONFIRMED** — pinned One UI 7 `S928BXXS4BYH2` profile; binary 5 or 6 supported, bit 7+ closed, bit ≤ 4 gets the simpler One UI 7 downgrade path. |
| **S24 Ultra variants** | SM-S928U / U1 / W / 0 / N | High-confidence candidate (same SoC/boot chain, scanned UNPATCHED on listed builds); universal/expert payload from your own model's One UI 7 ABL. |
| **S24 / S24+ Snapdragon** | SM-S921U/U1/W/0, SM-S926U/U1/W/0 | High-confidence candidate on UNPATCHED builds; expert mode. |
| **S24 / S24+ Exynos** | SM-S921B, SM-S926B | Not applicable — no Qualcomm `toolsfv` path. |
| **S25 series** | SM-S931/S936/S938/S937 (B/U/U1/W/0/N) | Likely candidate on older UNPATCHED builds (e.g. `S931BXXS8BZB5`, `S931BXXSCCZH1`, `S936BXXS5AYF6`, `S937BXXS2AYG8`, `S938BXXS4AYF2`); late builds (`…DDZJ1`) are PATCHED. Expert mode. |
| **S26 series** | SM-S948B/U/U1/W/0/N, SM-S942U/U1/W/0, SM-S946U/U1/W/0 | **No donor loader** — S26 shipped on One UI 8.5; no One UI 7 bootloader with the unlock screen ever existed for it. |
| **S26 / S26+ Exynos** | SM-S942B, SM-S946B | Not applicable — Exynos. |
| **S23 series** | SM-S911/S916/S918 (all variants) | **Ruled out** — offline scans of the stock `uefi.elf` return `NO-LOAD-PATH` (no `QuestLoadDebugToolsFv` path). |
| **Anything else** | Unknown Qualcomm Samsung with `toolsfv` | **Universal mode** — build from a One UI 7 ABL for your exact model, with unverified-donor warnings and the same hard preflight gates. |
| Bonus | SM-F956B (Z Fold 6) | Confirmed on hardware by getyahrootback; expert donor profile `F956BXXU2BYGB`. |

PATCHED builds (late-2026 updates such as `EZL1`, `DZJ1`, `EZK1`) are blocked outright.

## Requirements & build

- JDK 17+ (built with JDK 27), Android SDK platform 37 + build-tools 37.
- A GitHub account/token with `read:packages` for the `oneui-design` and SESL Maven packages (the Gradle build reads `GH_USERNAME` / `GH_ACCESS_TOKEN` from the environment). `./build.sh` fills both from the `gh` CLI automatically.

```bash
./build.sh :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk
./build.sh :app:testDebugUnitTest    # 22 JVM tests
```

The release APK is signed with the local debug keystore so it can be sideloaded directly; replace the signing config with your own keystore for distribution.

Optional: to run the payload-builder tests against a real Samsung ABL, copy `partitions/abl-oneui7.elf` from keyarr/oems24-audit to `app/src/test/resources/abl-byda.elf`. Without it those 8 tests are skipped; the other 14 still run.

## Using the app

1. Install the APK on the target phone and open it. Grant root when prompted (the app needs `su` → `uid=0`; temporary root must be re-obtained after every restart).
2. **Device** tab: confirm the verdict is one you expect. `CONFIRMED` (SM-S928B) is the hardware-verified path.
3. **Payload** tab: choose Samsung's One UI 7 BL package for your model (for SM-S928B: `BL_S928BXXS4BYH2` — `.zip`, `.tar.md5`, `abl.elf.lz4` or `abl.elf`). The app verifies hashes and saves the image.
4. **Unlock** tab, in order:
   - Step 1: check root.
   - Step 2: bring back OEM unlocking with `resetprop`, open Developer options, enable **OEM unlocking**, verify byte `0x7FFFF = 01`.
   - Step 3: back up `toolsfv` + `persistent` (saved under the app's external files `backup/` directory).
   - Tick the acknowledgement checkbox in step 4.
   - Run **all preflight checks** until every line is green.
   - Tap **Write payload to toolsfv**, type `WRITE`, and wait for `WRITE GOOD`.
   - Step 5: follow the Download-mode key sequence (Volume Up + Volume Down while plugging the cable, long-press Volume Up, confirm “Unlock bootloader?”). The phone wipes itself.
   - Step 6: verify `flash.locked=0`, `verifiedbootstate=orange`, `vbmeta.device_state=unlocked`.
5. **Never flash a Samsung BL file afterwards, never overwrite `toolsfv`, and never install OTA updates** — the unlock only survives while the old loader stays in `toolsfv`.

## How the method works

At boot, Qualcomm's `QcomBds` reads the `toolsfv` partition (PIT id 42, `quest.fv`, 2 MiB) before `abl` via `QuestLoadDebugToolsFv`, checks only the firmware volume's shape and never its signature (CVE-2026-25302), and runs a bootloader found there in place of the stock one. Samsung's One UI 7 `abl.elf` contains an outer FV of `0x252000` bytes that is too large for the 2 MiB partition; repacking cuts it to the packed content length, gives the packed file a fresh GUID and fixes checksums. The binary-version rollback counter lives in the signed wrapper, not in the FV, so the older loader runs and still offers Samsung's own unlock screen. Late-2026 boot code adds a non-ELF FV refusal that closes the route.

## Credits

- **rabaimor** — discovered the SM-S928B `toolsfv` method, wrote `s24u-unlock` and `make-file.py` (CC-BY-4.0).
- **keyarr** — `oems24-audit` and issue #10, independent reproduction and `toolsfv` repacker.
- **plomens / getyahrootback.com** — Fold 6 confirmation, offline bootloader scans and device tier data.
- **tribalfs** — `oneui-design` library (MIT).
- CVE-2026-25302 — Qualcomm QcomBds debug-FV load path.

## License

MIT for this app's code. The ported repacking algorithm follows `rabaimor/s24u-unlock` (CC-BY-4.0); attribution above. Samsung firmware files are not included.
