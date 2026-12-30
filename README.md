# OneUnlock

One UI–style Android app (built with [oneui-design](https://github.com/tribalfs/oneui-design)) that unlocks the bootloader of Qualcomm Samsung Galaxy phones through the **toolsfv** method ([rabaimor/s24u-unlock](https://github.com/rabaimor/s24u-unlock), [keyarr/oems24-audit](https://github.com/keyarr/oems24-audit/issues/10), CVE-2026-25302).

It detects the phone, builds the right One UI 7 bootloader payload from the BL package you import for your exact model, and walks the unlock step by step with hard safety gates.

**Download:** [OneUnlock 1.0.1 APK](https://github.com/NoNameBuilder/oneunlock/releases/latest) (signed with a debug keystore; sideload it on the phone).

## How it works

1. **Detect** — reads everything from the phone at runtime (`ro.product.marketname`, `ro.product.model`, `ro.build.version.incremental`, `ro.build.version.oneui`, `ro.soc.model`, boot props, battery, partitions). Nothing about the device is hardcoded in the UI.
2. **Parse** — decodes the Samsung PDA build number using the documented format `<model><region:2><update:U|S><binary:1-9A-F><generation><year><month:A-L><revision>` (also handles prefixed incremental strings such as `BP4A.251205.006.S928BXXU5DZDP`). Binary `A`–`F` map to 10–15.
3. **Import & build** — pick your own One UI 7 BL package (`BL_*.tar.md5`, its `.zip`, `abl.elf.lz4` or raw `abl.elf`). Nothing is downloaded automatically. The builder verifies the donor against the pinned SHA-256 where a profile exists, repacks the outer firmware volume, checks the FV shape/checksums/2 MiB fit, and verifies the output against the pinned 741,376-byte hash for the confirmed **SM-S928B** profile. Unknown Qualcomm Samsungs use universal (expert) mode with the same builder and gates.
4. **Unlock** — 5-step pager combining payload and unlock: Payload → Prepare (root + OEM switch) → Backup → Write (safety checks) → Unlock & verify.

## UI

- One UI dark/light theme that follows the phone's system setting automatically.
- Samsung's system font (`sec`, SamsungOne) on One UI devices, with Roboto fallback elsewhere.
- Two unscrollable single-screen tabs: **Device** and **Unlock**.
- Device page is an "About phone"-style single card: device tile, market name, product/model rows, then dotted section headers for Software and Status. No refresh button; data is detected on launch.
- Unlock page merges payload import and the unlock steps into one 5-step pager (Payload → Prepare → Backup → Write → Unlock) with Back/Next and a compact safety summary (only failing checks are listed).
- Animated page transitions, staggered card/row entrances, badge pulse, write-button bounce.
- Localized UI (system language): English, Romanian, Russian, Spanish, French, German, Portuguese, Chinese (Simplified).
- Floating icon bottom navigation (Device · Unlock).
- Adaptive full-bleed square launcher icon (no launcher padding), with themed-icon support.

## Support

| Family | Models | Status |
|---|---|---|
| Galaxy S24 Ultra | SM-S928B | **Confirmed** — pinned One UI 7 profile. Binary 5–6 supported; bit ≤4 gets the easier One UI 7 downgrade path; bit 7+ blocked. |
| Galaxy S24 Ultra (US/CA/CN/KR) | SM-S928U / U1 / W / 0 / N | High-confidence candidate on scanned UNPATCHED builds; expert mode. |
| Galaxy S24 / S24+ (Snapdragon) | SM-S921U / U1 / W / 0, SM-S926U / U1 / W / 0 | High-confidence candidate on scanned UNPATCHED builds; expert mode. |
| Galaxy S24 / S24+ (Exynos) | SM-S921B, SM-S926B | Not applicable — no Qualcomm `toolsfv` path. |
| Galaxy S25 series | SM-S931 / S936 / S938 / S937 (B/U/U1/W/0/N) | Likely candidate on older UNPATCHED builds; late builds (`…DDZJ1`) patched. |
| Galaxy S23 series | SM-S911 / S916 / S918 (all variants) | Ruled out — stock bootloader has no `QuestLoadDebugToolsFv` load path. |
| Galaxy S26 series | SM-S948U/U1/W/0/N, SM-S942U/U1/W/0, SM-S946U/U1/W/0 | No donor loader — S26 shipped on One UI 8.5; no One UI 7 bootloader ever existed. |
| Galaxy S26 / S26+ (Exynos) | SM-S942B, SM-S946B | Not applicable. |
| Galaxy S23 FE (US/CA) | SM-S711U / U1 / W | Candidate (Snapdragon 8 Gen 1) — unscanned; check stock BL first. |
| Galaxy S23/S24/S25 FE (Exynos) | SM-S711B, SM-S721*, SM-S731* | Not applicable. |
| Anything else | Unknown Qualcomm Samsung with `toolsfv` | **Universal mode** — build from a One UI 7 ABL for your exact model. |
| Bonus | SM-F956B (Z Fold 6) | Confirmed on hardware by getyahrootback. |

PATCHED builds (`EZL1`, `DZJ1`, `EZK1`, …) are blocked outright.

## Safety

Nothing is written until every gate passes, and the gates run again right before the write:

- Device verdict allows writing; root `uid=0`; required root tools present (`dd`, `blockdev`, `sha256sum`, `od`, `sync`, `readlink`, `stat`, `df`).
- Battery ≥ 25% and battery temperature ≤ 45 °C.
- Payload on disk matches its saved SHA-256, is bound to this exact model, is the pinned verified hash for confirmed profiles, and passes a structural check (FV signature/length/block count/header checksum, FFS header checksum, FFS GUID for pinned profiles, 0xFF padding, 512-byte alignment, fits the partition).
- `toolsfv` is a block device of the right size (from the profile: 2 MiB) and its major:minor differs from `abl`, `boot`, `system`, `super`, `vendor_boot` and `init_boot`.
- OEM unlocking byte `0x7FFFF` of `persistent` is `01`; `persistent_data_block` does not report false.
- Primary backup (`files/backup/toolsfv-orig.bin`) and a second copy in `/data/local/tmp/oneunlock-toolsfv-orig.bin` both match the live `toolsfv` partition hash; at least 64 MiB (or 2× the partition) free storage; no pending OTA.
- Explicit acknowledgement: data backed up, accounts removed, screen lock None, Auto Blocker off.
- Typing `WRITE` triggers a fresh re-check, then the write script re-verifies root, battery ≥ 25%, target block sanity/conflict, payload SHA, backup freshness (falls back to the secondary backup if the primary is missing/corrupt), is idempotent, keeps the screen on, hashes the untouched tail before/after, reads back the written prefix, and auto-restores + verifies on any mismatch.
- Restore picks whichever backup copy is present, verifies target sanity, writes it back and verifies its SHA-256.

## Build

Requires JDK 17+, Android SDK platform 37, and a GitHub token with `read:packages` for the SESL/oneui-design Maven packages (`./build.sh` gets it from `gh`).

```bash
./build.sh :app:assembleRelease      # app/build/outputs/apk/release/app-release.apk (~3.2 MB, R8)
./build.sh :app:testDebugUnitTest    # 29 JVM tests
```

The release APK is signed with the local debug keystore for sideloading; swap in your own keystore before distributing.

Optional: copy `partitions/abl-oneui7.elf` from keyarr/oems24-audit to `app/src/test/resources/abl-byda.elf` to run the payload-builder tests against a real Samsung ABL (otherwise those tests skip).

## Usage

1. Install the APK on the target phone and open it. Grant root when prompted (temporary root must be re-obtained after each restart).
2. **Device** — confirm the verdict and detected details.
3. **Unlock** — step 1 Payload: import a One UI 7 BL package for your exact model (for SM-S928B, the hardware-tested `S928BXXS4BYH2` package). No online fetching.
4. Continue the pager: Prepare, Backup, Write, Unlock.
5. Never flash a Samsung `BL` file afterwards, never overwrite `toolsfv`, and never install OTA updates.

## Credits & license

Method: **rabaimor** (s24u-unlock, CC-BY-4.0), **keyarr** (oems24-audit), **plomens / getyahrootback.com** (Fold 6 + offline scans). UI: **tribalfs** (oneui-design, MIT).

MIT for this app's code; the repacking algorithm is a Kotlin port of `make-file.py` (attribution above). Samsung firmware files are not included.
