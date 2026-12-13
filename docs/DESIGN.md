# Dual-mode init_boot (lhasa) — DESIGN

One custom `init_boot_a` image supporting **both** BANK and ROOT profiles via a
boot-time flag. Device: Xiaomi 2608BPX34C (lhasa), HyperOS OS4.0.26.0, A/B slot
`_a`, boot image **v4**, ramdisk compressed with **lz4-legacy**, AVB footer +
vbmeta tail. No device operations were performed; everything here is host-side.

Status of this document: reflects the **revised architecture** (Main-agent IRC
2026-10-29): stock policy always loads in `selinux_setup`; the mode decision
moves to an init-derived early root service after vold has provisioned the
fscrypt DE keys. The originally contracted "decide before policy load" design
was dropped because DE storage is not readable before vold runs in second
stage (see §6).

---

## 1. Boot chain (revised)

```
kernel
  └─ /init (init_boot ramdisk) = forked magiskinit   [first stage, PID 1]
       ├─ prepare_data(): tmpfs /data, stash magiskinit/.backup/overlay.d   (v31.1, unchanged)
       ├─ hijack_init_with_switch_root(): stock init restored, magiskinit
       │   bind-mounted over /system/bin/init via the /sdcard switch-root trick
       └─ exec stock first-stage init                       (v31.1, unchanged)
            └─ init re-execs "selinux_setup" → lands on forked magiskinit (2nd stage)
                 ├─ unmount hijack, argv[0] := /system/bin/init          (v31.1, unchanged)
                 ├─ patch_ro_root():
                 │    ├─ tmp_dir (/sbin | /debug_ramdisk) staging
                 │    ├─ extract magisk.xz, init-ld.xz from ramdisk overlay
                 │    ├─ cp /proc/self/exe → tmp_dir/bankmode            [FORK]
                 │    ├─ inject_bankmode_rc() into patched init.rc       [FORK]
                 │    └─ handle_sepolicy(): stage /dev/preload.so +
                 │         setenv LD_PRELOAD                             [FORK: no patching]
                 └─ exec real init "selinux_setup"
                      ├─ init loads STOCK policy natively (security_load_policy
                      │  NOT interposed)  → /sys/fs/selinux/policy byte-identical
                      │  to a stock boot
                      └─ init's security_setenforce() → interposed no-op   [FORK]
                         → system stays permissive
                           │
   late-fs: mount_all --late → /data + fscrypt DE keys → vold ready
                           │
                 `bankmode` service (oneshot, u:r:init:s0, permissive window):
                      ├─ poll /data/user_de/0/com.ooxxcc.bankmode/files/mode (≤55 s)
                      ├─ flag=="root": SePolicy(/sys/fs/selinux/policy)
                      │    → magisk_rules() (+ /data/adb/magisk/sepolicy.rule)
                      │    → write /sys/fs/selinux/load   (live reload, permissive)
                      ├─ flag=="bank"/missing/unreadable/parse-fail:
                      │    delete tmp_dir/magisk + tmp_dir/init-ld (clean surface)
                      ├─ write 1 → /sys/fs/selinux/enforce   (both branches)
                      └─ write decision → /dev/.bankmode
                           │
   post-fs-data / service / boot-complete triggers (enforcing):
        exec u:r:magisk:s0 -- tmp_dir/bankmode <trigger-arg>
          ├─ decision=="root": execve tmp_dir/magisk <arg>  → official Magisk
          │   daemon (magisk.xz) starts, zygisk injects at zygote start
          └─ decision=="bank": exit 0  (or init skips: seclabel invalid)
```

Key property: **the stock policy is loaded by init itself through its own
`security_load_policy()`** — the fork never touches the policy bytes in bank
mode, so `/sys/fs/selinux/policy` is byte-identical to a stock boot (the
bank-verified clean state, "T6-equivalent").

## 2. Fetched + patched source

- **Magisk v31.1** (`https://github.com/topjohnwu/Magisk`, tag `v31.1`,
  commit `0972f67d97f9b6302b67c5171283330c74114b4a`, all submodules) at
  `work/dual-init/Magisk/`.
- Patch: `work/dual-init/dual-init-magisk-fork.patch` (714 lines, includes the
  new file). Applied/kept in `Magisk/`; `build.sh` applies it idempotently.
- The device runs Magisk 31.1; the daemon binary (`magisk.xz`) used by ROOT
  mode is the **official v31.1 binary already present in the provided
  magisk image** (`out/magisk-unpack/rd/overlay.d/sbin/magisk.xz`) — not
  rebuilt, so R-state behavior equals today's.

## 3. Fork plan — file:function level

All paths relative to `Magisk/native/src/`.

| # | File : Function | Change |
|---|---|---|
| 1 | `init/preload.c` : `preload_init`, new `enforce_watchdog`, `security_setenforce` | **Rewritten.** Drops the `security_load_policy` interposition (init loads stock policy natively). Adds `security_setenforce()` no-op (symbol interposition via `LD_PRELOAD` lookup order — same mechanism v31.1 uses for `security_load_policy`), suppressing init's transition to enforcing during `selinux_setup`. Constructor spawns a detached watchdog thread: after 90 s, if `/dev/.bankmode` is absent (decision service never ran), it writes `1` to `/sys/fs/selinux/enforce` so a byte-clean enforcing state can never be left in permissive. Constructor still `unsetenv(LD_PRELOAD)` + `unlink(/dev/preload.so)` so every init child gets a clean env. |
| 2 | `init/selinux.rs` : `MagiskInit::handle_sepolicy_impl` | **Rewritten.** v31.1's strategy enum (LdPreload/SelinuxFs/Legacy), the FIFO mocks, the forked policy-patching child and the `preload_ack` handshake are all deleted. The function now only stages `init-ld → /dev/preload.so` and sets `LD_PRELOAD`. No policy data ever flows through magiskinit. |
| 3 | `init/rootdir.rs` : `inject_magisk_rc` → `inject_bankmode_rc` | Rc injection replaced. Injected rc (tmp_dir templated): `service bankmode {tmp}/bankmode --decide` (`user root`, `seclabel u:r:init:s0`, `oneshot`, `disabled`) + `on late-fs: start bankmode` + trigger passthroughs (`post-fs-data`, `vold.decrypt=trigger_restart_framework`, `nonencrypted`, `sys.boot_completed=1`) as `exec u:r:magisk:s0 0 0 -- {tmp}/bankmode <arg>`. |
| 4 | `init/rootdir.cpp` : `patch_rc_scripts` | Zygote-restart injection now routes through `{tmp}/bankmode --zygote-restart` (seclabel unchanged, `MAGISK_PROC_CON`). |
| 5 | `init/rootdir.cpp` : `MagiskInit::patch_ro_root` | After `extract_files(false)`: `cp_afc("/proc/self/exe", "bankmode"); chmod 0755` — stages the decision binary (this fork itself) into the tmp_dir. |
| 6 | `init/bankmode.rs` : new module — `bankmode_main`, `decide`, `poll_flag`, `live_patch`, `clean_bank_surface`, `enforce`, `passthrough`, `write_decision` | The mode-deciding service (§4/§5). |
| 7 | `init/init.rs` : `main` | Dispatch by `argv[0]` basename: `bankmode` → `crate::bankmode::bankmode_main` (alongside the existing `magisk` → `magisk_proxy_main`). |
| 8 | `init/lib.rs` | `mod bankmode;`; cxx bridge renamed `inject_bankmode_rc`; `preload_policy`/`preload_ack` externs removed (clean cutover; `init.hpp` defines/`PRELOAD_POLICY`/`PRELOAD_ACK` deleted). |
| 9 | `init/init.hpp` | `PRELOAD_POLICY`, `PRELOAD_ACK`, `preload_policy()`, `preload_ack()` removed; only `PRELOAD_LIB` remains. |

Unchanged and load-bearing (v31.1 verified): first-stage handover
(`init.rs::first_stage`, `twostage.rs::hijack_init_with_switch_root`,
`mount.rs::prepare_data/exec_init`), `.backup/init.xz` restoration
(`rootdir.cpp::backup_init`/`unxz_init`), `patch_ro_root` overlay/rc mechanics,
`.backup/.magisk` config parsing (`rootdir.rs::parse_config_file`,
`mount.cpp`).

## 4. ROOT branch (flag == "root")

1. `live_patch()` — `magiskpolicy --live` equivalent using the in-tree
   `magiskpolicy::ffi::SePolicy`: `SePolicy::from_file("/sys/fs/selinux/policy")`
   → `magisk_rules()` (exact v31.1 rule set: `magisk` proc domain, `magisk_file`,
   zygisk allows, `deny init adb_data_file dir search` anti-probe rules, …)
   → `load_rules()` of `/data/adb/magisk/sepolicy.rule` if present (parity with
   Magisk's early rule loading) → `to_file("/sys/fs/selinux/load")`.
   Executed inside the permissive window → succeeds even where the stock policy
   would deny `load_policy` (AVCs are audit-only).
2. `enforce()` — write `1` to `/sys/fs/selinux/enforce`.
3. Decision recorded in `/dev/.bankmode` ("root").
4. At the `post-fs-data` trigger init execs `{tmp}/bankmode --post-fs-data` with
   seclabel `u:r:magisk:s0` (now a valid domain post-patch; v31.1 parity);
   `passthrough()` execve's the **official v31.1 daemon** `{tmp}/magisk
   --post-fs-data`. The daemon picks up zygisk at zygote start (later than
   post-fs-data) — same ordering as today's R-state. `--service`,
   `--boot-complete`, `--zygote-restart` passthroughs mirror the stock magisk rc.

Resulting R-state = current Magisk behavior (patched policy + daemon + zygisk).

## 5. BANK branch (flag missing / unreadable / "bank" / parse fail)

1. `clean_bank_surface()` — deletes staged `{tmp}/magisk` and `{tmp}/init-ld`
   from the tmpfs overlay.
2. `enforce()` — stock policy, enforcing. The policy was loaded by init itself,
   unmodified → `/sys/fs/selinux/policy` byte-identical to stock (kernel
   re-serialization is deterministic for a given input blob).
3. Decision "bank" recorded; later magisk rc trigger execs fail their
   seclabel (`u:r:magisk:s0` does not exist in the stock policy) and init logs
   and skips them — the only residual noise, invisible to apps (init logs are
   not readable without root; kernel audit likewise).

Observable bank surface (T6-equivalence): policy bytes stock-clean; no magiskd;
no magisk props; no magisk mounts; `LD_PRELOAD` unset for all children;
`/dev/preload.so` unlinked by its own constructor; no `ro.` prop changes;
cmdline untouched. The fork binary exists as `{tmp}/bankmode` + the (deleted)
ramdisk overlay — not on the policy path.

## 6. Permissive window — residual risk (dedicated section, per contract)

**Window:** from `selinux_setup` (stock policy loaded, enforcing suppressed) to
the `bankmode` decision (late-fs, after `mount_all --late` provisions fscrypt DE
keys; typically a few seconds, worst case ~75 s if DE keys are late).

**Why it exists:** the flag lives in DE storage which only becomes readable
after vold/fscrypt key provisioning in second stage — strictly after policy
load. (This is why the original "read the flag before policy load" contract
item was unimplementable as specified and was replaced by this architecture.)

**Exposure during the window:**
- SELinux is permissive with the stock policy: mandatory access control is
  audit-only. Native daemons run as designed (no magisk injection exists yet),
  so the added exposure is limited to "what a compromised high-privilege
  process could do without MAC" for those seconds.
- Kernel audit log of the window is unreadable without root (per Main), so the
  window is not observable by the bank through that channel.
- After `enforce`, the policy content per state is exactly R-state (root) or
  byte-clean stock (bank); app-side observation happens post-window.

**Mitigations:**
- Watchdog thread in `preload.so` enforces at T+90 s if no decision happened
  (crash / rc-injection failure) → cannot boot stuck permissive.
- Failure direction is always toward BANK: unreadable flag, parse failure,
  live-patch failure (e.g. watchdog raced the patch), or bankmode crash all
  yield a stock-clean enforced policy.
- Decision file `/dev/.bankmode` is written only *after* enforcement, so a
  crash can never leave "decided root" + permissive.

**Residual risks:**
- If HyperOS init were to enforce through a path other than libselinux's
  `security_setenforce` (e.g. direct attribute write), the suppression hook
  would miss it → enforcing happens early → the root live-patch would be
  denied by the stock policy → root mode silently degrades to a clean enforced
  boot (bank direction, fail-safe). Verified: AOSP `system/core/init/selinux.cpp`
  calls `security_load_policy` (line ~638) and `security_setenforce` (line ~429)
  as plain libselinux symbols — both interposable; HyperOS deviation not
  verifiable offline [INFERENCE: HyperOS init tracks AOSP here].
- DE-key provisioning later than the 55 s poll deadline → bank default for that
  boot (user retries the switch). Never a bootloop.
- `magiskd` start depends on init's `post-fs-data` trigger; if an OEM rc moves
  zygote start before post-fs-data, zygisk injection could be missed on that
  boot (root degrades to non-zygisk until reboot; policy is still correct).

## 7. Repack chain (host-only)

Tooling (fetched, vendored under `tools/`):
- AOSP `platform/system/tools/mkbootimg` (`unpack_bootimg.py`, `mkbootimg.py`)
  — boot v4 header, page-aligned layout: header page (4096 B) → ramdisk pages
  → (no kernel); `boot_signature_size` field @1580 read and reported if set
  (lhasa image: 0).
- GNU `lz4` CLI: `-d` to unpack, `-l -9` to rebuild **lz4-legacy** (magic
  `02 21 4C 18` — matches the original ramdisk format exactly).
- `tools/dual_repack.py` — cpio (newc) parser/writer + image assembler.
  - magisk input (dry run): replace `init` entry with the fork, replace
    `overlay.d/sbin/init-ld.xz` with `xz(CRC32)` of the forked preload
    (identical stream flags to the originals), keep `magisk.xz`, `.backup/*`.
  - stock input: rename `init` → `.backup/init.xz`, add `.backup/.magisk`
    (`KEEPVERITY=true`, `KEEPFORCEENCRYPT=true`, `RECOVERYMODE=false`,
    `VENDORBOOT=false`, `PREINITDEVICE=metadata`, `SHA1=sha1(stock img)`),
    `.backup/.rmlist` (NUL-separated overlay paths — byte-format copied from
    the magisk image), `overlay.d/sbin/{magisk.xz, init-ld.xz}`, fork as `init`.
  - assembly: `mkbootimg.py --header_version 4 --os_version/--os_patch_level
    decoded from the base header --cmdline ""`, vbmeta blob (copied
    byte-identical from the base image — stale hash descriptors, the exact
    semantics of the currently-booting Magisk image on an unlocked bootloader)
    placed at the 4K-aligned payload end, **AVB footer rewritten at the very
    end of the image** (`vbmeta_offset/vbmeta_size/original_image_size` =
    new offsets), zero-padded to the base file size (16 MiB).

`repack.sh <base> <magiskinit> <init-ld> <out>` wraps the above and re-parses
the output header as verification.

**Dry-run evidence** (`out/repack-dryrun.log`, input = provided magisk image):

```
in : init_boot_a_magisk.img  sha256 655c72349249e803d17f5d18005ff6cfacac595c4d7026df4b0c13e78c97a223  (16 MiB)
out: init_boot_a_dual.img    sha256 faa34b15de8606b0bda54010e2f13266bc651c37d69e14c88c8ecc65dfa24241  (16 MiB)
ramdisk: 2320033 -> 2359214 bytes (lz4 legacy, decompressed cpio valid: 36 entries + TRAILER)
init replaced: True (fork binary byte-equal), init-ld.xz replaced: True
magisk.xz preserved byte-identical (146424 B), .backup/.magisk/.rmlist preserved
vbmeta@0x241000 byte-identical to input's; footer@EOF rewritten (orig_isz=vbmeta_off=0x241000)
output header re-parsed: v4, os 17.0.0 / 2026-09, kernel_size 0
```

**Stock-path evidence** (simulated: stock ramdisk reconstructed from the real
stock init in `.backup/init.xz`, image `out/repack-tmp/simulated-stock.img`;
output `out/init_boot_a_dual_stock-sim.img`, sha256 `7cf97708…`): tool produced
`.backup/init.xz` (round-trips to the 2795280-byte stock init),
`.backup/.magisk` with computed SHA1, `.backup/.rmlist`,
`overlay.d/sbin/{magisk.xz, init-ld.xz}` from the reference image, fork as
`init`, vbmeta+footer tail correct.

Final build note: the **stock** image (`/data/local/tmp/stock_init_boot.img`,
sha256 70daeab5…) is NOT on this host. For the real image, pull it to host
(offline pull is out of scope here) and run:

```
./repack.sh <stock.img> out/arm64-v8a/magiskinit out/arm64-v8a/init-ld \
            out/init_boot_a_dual_stock.img   # 5th arg (reference magisk img) defaults to work/img/init_boot_a_magisk.img
```

`dual_repack.py` auto-detects stock mode: `init` → `.backup/init.xz`,
`.backup/.magisk` is regenerated with `SHA1=sha1(<stock img>)`, `magisk.xz`
comes from the reference magisk image, and the forked `init-ld` replaces the
stock-ramdisk's absence of an overlay.

## 8. Bootloop safety matrix

| Failure | Result |
|---|---|
| flag file missing / unreadable / garbage / write torn | bank (clean enforced stock) |
| `bankmode` service crashes before deciding | watchdog enforces stock-clean at T+90 s |
| rc injection fails (no `bankmode` service) | watchdog enforces stock-clean |
| live patch fails (race / denial) | stock policy stays loaded, enforcing; bank-clean |
| DE keys late (> poll deadline) | bank for that boot; retry switch |
| preload.so fails to load | stock boot entirely (no fork behavior at all) |
| watchog unable to write enforce | unchanged v31.1-magiskinit risk profile (not new) |

Default is bank in every ambiguous case (contract item 4).

## 9. Build

`./build.sh`:
1. Applies `dual-init-magisk-fork.patch` to `Magisk/` (idempotent).
2. Fetches **ONDK r30.1** (`build.py ndk`, from `github.com/topjohnwu/ondk`
   releases — Magisk's own NDK+rust toolchain) into `Magisk/sdk/ndk/magisk`
   (needs `ANDROID_HOME`; the script exports `Magisk/sdk`).
3. `python3 build.py -r native magiskinit` — ndk-build (`B_PRELOAD` → preload
   shared lib; `B_INIT`+`B_CRT0` → static magiskinit) + cargo `-p magiskinit`
   (aarch64-linux-android); `config.prop` pins `version=31.1`,
   `versionCode=31100` (daemon handshake consistency; the daemon itself is the
   official binary), `abiList=arm64-v8a`.
4. `llvm-strip --strip-debug` on magiskinit (v31.1 release parity; APP_STRIP_MODE
   is `none` in-tree), artifacts → `out/arm64-v8a/{magiskinit, init-ld}`.

Workstation-specific workaround: the system `rm`→trash hook fails on
non-existent paths and breaks ndk-build's internal `rm -f` cleanup steps; a
semantics-correct shim is provided at `tools/rmshim/rm` and prepended to PATH
**inside build.sh only** (existing files still go to trash; missing files are
silently skipped, which is what `rm -f` means). `build.sh` itself never runs
`rm -rf`.

Final artifacts (this host):
```
out/arm64-v8a/magiskinit  sha256 f7f3e04dda55c011c79913c3a48aa09cea9a34039c68d1a9a44bcbb8a70e18ce  (319560 B, static aarch64)
out/arm64-v8a/init-ld     sha256 189d70837e95ed260d3370ed78fe54e02001a48de4ab7f509e7c9e6ea20687d8  (5032 B, aarch64 Android shared)
```
Verified in the fork binary: `/data/user_de/0/com.ooxxcc.bankmode/files/mode`,
`/dev/.bankmode`, `bankmode` rc strings present; `init-ld` exports exactly
`security_setenforce` and no `security_load_policy`.

## 10. Open items / notes

- **Stock image required at final-test time** (build-time too, for the SHA1 in
  `.backup/.magisk`). Present on device at `/data/local/tmp/stock_init_boot.img`;
  hash must be verified (`70daeab5…`) before use.
- `versionCode=31100` follows Magisk's major*1000+minor*100 scheme [INFERENCE:
  exact v31.1 code; non-critical — the forked init performs no daemon handshake
  in the revised architecture, the daemon is the official binary].
- The companion app (`com.ooxxcc.bankmode`) must be `directBootAware` and write
  the plain-text flag (`"root"`/`"bank"`) to its own DE files dir; recommended
  write pattern: temp file + `rename` for atomicity.
- Both profile switches after the one-time flash are: app writes flag + reboot.
  No fastboot needed in either direction.
- `bankmode`'s `--decide` runs with seclabel `u:r:init:s0` (valid in stock
  policy); during the permissive window the stock policy's absence of an
  init→tmpfs-execute allow is audit-only, so the exec succeeds.
- The `magisk.xz` daemon is only extracted to the tmpfs overlay and is deleted
  by `bankmode` in bank mode before it can ever be started.
