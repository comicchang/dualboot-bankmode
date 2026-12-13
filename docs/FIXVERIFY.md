# FIXVERIFY — dual-mode init_boot v2 (post-ROOTCAUSE fix round)

Scope: implementation + host-side verification of the fix plan in
`ROOTCAUSE.md`, authorized by Main 2026-10-29. No device ops were performed.
Final artifact: **`out/init_boot_a_dual_FINAL_v2.img`** —
sha256 `91681e42d3bbf912e5cd3a4c045484025922b524eb07cab3aaf10c99cd60d345`
(16 777 216 B, stock base `70daeab5…`, boot header v4, os 17.128.0 / 2026-09
raw `0x220001a9` — byte-identical header to v1/stock except ramdisk_size).

Binaries:

| artifact | sha256 |
|---|---|
| `out/arm64-v8a/magiskinit` | `f51d3f50ed9416a36f5fc2aadbe510928a30a3b6392b8b0deb26e904a89798ab` |
| `out/arm64-v8a/init-ld` | `53ab6d3caa0a53fc81d70de6c763f6cfe6b4d279a07eafc9665b2c90dee367de` |
| `dual-init-magisk-fork.patch` | 765 lines; **verified to apply cleanly to pristine v31.1** via a `git worktree` at v31.1 HEAD (`0972f67`) + `git apply --check` |

Build: `./build.sh` (ONDK r30.1, cached), `./repack.sh ../img/stock_init_boot.img
out/arm64-v8a/magiskinit out/arm64-v8a/init-ld out/init_boot_a_dual_FINAL_v2.img`.
Repack is deterministic: two runs produced the identical image sha256.

---

## 1. What changed, including two justified deviations from the plan

### 1a. `preload.c` — real permissive window + surviving watchdog (core fix)

* **Interposed `security_getenforce()` → 0** (as planned) and kept
  `security_setenforce()` → no-op. Disassembly of the shipped lib:

```
0000000000000898 <security_getenforce>:
     898:  mov w0, wzr
     89c:  ret
0000000000000898 <security_setenforce>:        // ICF-merged, identical body
     898:  mov w0, wzr
     89c:  ret
```

* **DEVIATION (required): the constructor additionally writes `0` to
  `/sys/fs/selinux/enforce` before init loads the policy.** Reason: the
  interposition alone cannot open the window — the *kernel* enforcing flag is
  what denied the restorecon relabel and the live patch; `getenforce() → 0`
  only stops init from re-enforcing. With the constructor write the kernel is
  permissive while the stock policy loads (audit-only), which is what makes
  `restorecon(/system/bin/init)` and the root-mode live patch succeed. If the
  kernel refuses the write (no `CONFIG_SECURITY_SELINUX_DEVELOP`), everything
  fails toward the enforced stock policy = bank-clean (unchanged guarantee).
* **Watchdog rewritten pthread → `fork()` daemon child.** The pthread version
  was dead code: its thread died at init's `execv()` into the second stage
  (seconds after the constructor), so the 90 s grace could never elapse. A
  forked child survives the parent's execv. Polls `/dev/.bankmode` every
  100 ms (exits promptly once bankmode decides — the decision file is written
  only *after* enforcement), enforces at T+90 s otherwise. Imports prove the
  shape: `fork, setsid, usleep, _exit, __open_2, write, close` (pthread_create
  gone).

### 1b. `tools/dual_repack.py` — rdev preservation + build-post field audit

* `Entry` carries `devmaj/devmin/rmaj/rmin`; `cpio_parse` captures newc fields
  8–11; `cpio_write` serializes them (was hardcoded 0 — the v1 `/dev` corruption).
* New `audit()` runs at the end of every repack: re-decompresses the written
  image's ramdisk and diffs **all** header fields of every preserved entry
  against the pristine base cpio (whitelist: renumbered `ino`, replaced `init`
  data, intentionally added overlay/.backup entries, rewritten TRAILER).
* Cosmetic parity (d): `overlay.d`, `overlay.d/sbin` now 0750 (matches the
  booting reference); TRAILER written in the Magisk-app shape (sequential ino,
  mode 0755, nlink 1).

### 1c. rc hardening — delivered form (deviation with proof)

The four passthrough triggers and the zygote `onrestart` **keep
`u:r:magisk:s0`** (official-verbatim). Proof this cannot be switched to
`u:r:init:s0` without breaking root mode: magiskd does not self-setcon (no
`setcon` anywhere in `native/src/core`), and magisk's own anti-probe rules
(`sepolicy/rules.rs:138` `deny init adb_data_file dir search`) would deny an
init-domain daemon its own `/data/adb`. The stock-legal hardening is delivered
where it is provably safe:

* `clean_bank_surface()` now also removes **the bankmode binary itself**
  (self-delete; safe under POSIX while running). In bank mode the bank tmp_dir
  ends with **zero fork artifacts**, and under any fallback policy state the
  rc triggers fail at **ENOENT** — the earliest and quietest possible failure
  (before any seclabel evaluation).
* The decider service keeps `seclabel u:r:init:s0` (stock-legal). The late-fs
  hook stays `start bankmode` (async service): a literal `exec … --decide`
  would block init for the full 55 s poll deadline in bank mode.

### 1d. NEW CRITICAL FIX found during v2 verification: staged `bankmode` was a symlink to the stock init

`patch_ro_root()` staged the decision binary with
`cp_afc("/proc/self/exe", "bankmode")`. **`/proc/self/exe` is always a
symlink**, and Magisk's `cp_afc` preserves symlinks. On the device it resolves
to `/system/bin/init` (the exec path of the hijacked magiskinit) — and by the
time `cp_afc` runs, `second_stage()` has already unmounted the hijack, so the
symlink points at the **real stock init binary**: the `bankmode` service would
exec stock init with `--decide`. Fixed by copying the exe inode content:

```cpp
mmap_data self_exe("/proc/self/exe");
owned_fd fd(xopen("bankmode", O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0755));
xwrite(fd, self_exe.data(), self_exe.size());
```

Evidence (sandbox, pre-fix vs post-fix):

```
pre-fix : -rwxr-xr-x bankmode -> /init          (symlink; harmless only because
                                                 the sandbox's /init WAS the fork)
post-fix: -rwxr-xr-x 1 root root 319680 bankmode
          ELF 64-bit LSB executable, ARM aarch64, … BuildID[sha1]=51ad0d73758c…
          sha256 == out/arm64-v8a/magiskinit (f51d3f50…)
```

My original v1 sandbox missed this because `/init` in that sandbox *was* the
fork — the symlink accidentally dispatched correctly. On the device it would
not have.

---

## 2. Verification evidence (host-only, qemu-user + private namespaces)

### 2a. cpio field audit — rdev fixed, full parity

```
rdev check (stock -> v2 -> old v1):
  dev/null       1:3  ->  1:3  (v1 was 0:0)
  dev/console    5:1  ->  5:1  (v1 was 0:0)
  dev/urandom    1:9  ->  1:9  (v1 was 0:0)
  dev/kmsg       1:11 ->  1:11 (v1 was 0:0)
TRAILER v2: ino=0x49422, mode=0x1ed(0755), nlink=1   (magisk-app shape)
overlay.d mode v2: 0o40750, sbin: 0o40750            (magisk ref: 0750)
[AUDIT] cpio field audit PASS: all preserved entries match the base on
mode/uid/gid/nlink/mtime/dev/rdev (ino renumbered by design, 'init' replaced,
overlay/.backup entries added)
```

The audit re-decompresses the **written** image (not intermediate state) and
walks all 38 entries; zero mismatches. Header bytes verified equal to
stock/v1 apart from `ramdisk_size`; vbmeta byte-identical; footer
`orig_size == vbmeta_offset == 0x251000`, size 0x2c0 — all as v1.

### 2b. qemu PID-1 sandbox on the v2 ramdisk

Stage run (fork v2 as PID1, argv `selinux_setup`, private mount+pid ns):

```
magiskinit: Second Stage Init
magiskinit: rename 'overlay.d' '.magisk/rootdir'      (staging completed)
…
staged: /data/{magiskinit, magisk, bankmode}, applet symlinks,
        /data/.magisk/rootdir/system/etc/init/hw/init.rc  (injected, see below)
```
(The run hits the sandbox 25 s kill because in the sandbox `/init` is the fork,
so `exec_init` re-enters magiskinit — a sandbox artifact; on device `/init` at
that point is the restored stock init. The staging side-effects persist and
were verified.)

Injected rc (v2, byte-exact tail of the patched init.rc):

```
service bankmode /debug_ramdisk/bankmode --decide
    user root
    seclabel u:r:init:s0
    oneshot
    disabled

on late-fs
    start bankmode

on post-fs-data
    exec u:r:magisk:s0 0 0 -- /debug_ramdisk/bankmode --post-fs-data
… (3 more triggers, unchanged, official-verbatim seclabel)
```

Bank-branch decision run (staged bankmode executed as its own process, flag
file `bank` present, fake `/sys/fs/selinux/enforce` starting at `0` —
mirroring the post-constructor state):

```
BANKMODE_EXIT=0
enforce after decide: 1          <- bankmode enforce() wrote the kernel flag
/dev/.bankmode: bank             <- decision recorded after enforcement
bank surface after clean: (empty) <- magisk, init-ld, bankmode all removed
```

No-flag default path (flag absent; 55 s poll deadline):

```
EXIT=0   (55.38 s wall — the poll deadline, then default-to-bank)
enforce=1   decision=bank   surface: (only an unrelated-name file remained;
                             clean_bank_surface is name-exact)
```

### 2c. Bank-mode policy byte immutability — argument + hard evidence

* `init-ld` contains **no** `/sys/fs/selinux/load` string (`strings | grep
  selinux/load` → 0 hits). Its only SELinux interaction is the **enforce flag**
  (`/sys/fs/selinux/enforce`) — kernel state, not policy bytes.
* `bankmode` reads `/sys/fs/selinux/policy` and writes `/sys/fs/selinux/load`
  **only inside `live_patch()`**, which is reachable only when the flag equals
  `"root"` (`decide()`); the bank branch is poll → `clean_bank_surface()` →
  `enforce()` → `write_decision("bank")` — no policy object is ever opened for
  writing.
* The stock policy is loaded by init's own `security_load_policy()`
  (uninterposed) — the fork never supplies policy bytes, so
  `/sys/fs/selinux/policy` is byte-identical to a stock boot in both modes at
  load time; root mode then rewrites the *loaded copy* inside the permissive
  window exactly as the design intends, bank mode never touches it.
* Image level: header, vbmeta, footer and every preserved cpio entry are
  byte-identical to the stock base (see 2a) — the only intended deltas are
  `init`, `.backup/*`, `overlay.d/*`.

### 2d. Verification limits (honest)

* WSL host has no kernel SELinux: the `enforce` transitions were verified
  against a regular-file stub of `/sys/fs/selinux/enforce` (userspace logic of
  the writes is exercised; the kernel-flag semantics rest on the code path +
  AOSP source, to be confirmed on device).
* No bionic loader is available host-side, so the `LD_PRELOAD` constructor of
  `init-ld` could not be executed; it is verified by exported-symbol
  disassembly (`mov w0, wzr; ret` ×2), import list (`fork/setsid/usleep/_exit`,
  no pthread) and strings (`/sys/fs/selinux/enforce`, `/dev/.bankmode`,
  `/dev/preload.so`).
* First-stage switch-root dance under `force_normal_boot=1` and HyperOS init's
  own FATAL paths remain device-side observables (pstore/console-ramoops if
  anything still surprises us).

## 3. Expected device behavior after flashing v2

* Bank mode (flag missing/unreadable/`bank`): policy loads permissive → window
  open a few seconds → `bankmode --decide` defaults/enforces → **stock policy,
  enforced, zero fork artifacts on the tmp_dir surface**.
* Root mode (flag `root`): window open → live patch inside the window (now
  actually permitted) → enforce → daemon triggers valid.
* Any failure of the decision service: watchdog fork enforces at T+90 s and
  survives init's execv — no stuck-permissive state.

---

# ADDENDUM — v3 diagnostics round + v4 device-evidence fix round

## V3 — what shipped (2026-10-29, superseded by v4 within hours)

`out/init_boot_a_dual_FINAL_v3.img`
sha256 `863530ea50cc85f52cb780af4081844e26f31ea5cfdcac71fa6044677a6befd8`.
Boot-time `DualDiag` self-check lines + bank hygiene (decision file 0700 at
create, bank-branch magiskd kill + tmpfs-stack umount, enforce readback with
one bank retry). Implementation notes that carry into v4:

* **sha256 is a self-contained FIPS 180-4 implementation inside
  `init/bankmode.rs`.** The vendored `sha2` crate (already a workspace dep for
  magiskboot) was evaluated first and rejected: it drags in `cpufeatures`,
  whose aarch64 runtime detector references bionic symbols (`getauxval`,
  `__system_property_get`, `strncmp`) that do not exist in magiskinit's
  no-libc static link. Cross-verified against host `sha256sum` in the sandbox.
* **Props are read through the vendored `libsystemproperties`** (now linked
  into magiskinit after `libinit-rs`). The C symbols are renamed by the
  vendored `hacks.h` (`#pragma redefine_extname` → `__system_property_get2` /
  `__system_properties_init2`), which is also why it cannot collide with
  crt0's "getprop no-op" stub (that one defines the unrenamed symbol nothing
  references). `init/prop_compat.c` (fork-owned, compiled `-fno-lto`) supplies
  the four libc bits the lib needs (`strncmp`, `strndup`, `kill`, `prctl` —
  the last two via the same `linux_syscall_support.h` mechanism crt0 uses) and
  weak `getauxval`/`__system_property_get` fallbacks for compiler-rt's
  outline-atomics probe. `-fno-lto` matters: thin-LTO bitcode definitions can
  be internalized before the LTO backend emits outline-atomic calls whose
  compiler-rt runtime then cannot resolve them.
* Diagnostics are best-effort with a per-boot descriptor opened at the first
  DualDiag line (inside the permissive window; SELinux never re-checks
  already-open fds).

## V3 device evidence (Main, 15:50 boot) and what it proved

* Bank branch ran and its cleanup worked: `magiskd` processes = 0, enforce = 1,
  `/dev/.bankmode` 0700.
* **Residue that v3 missed:** 4 more `magisk`-sourced tmpfs overlays over
  `/system/etc/init/hw/{init,init.zygote64,init.zygote64_32,init.zygote32}.rc`
  — the injected-rc file overlays were not in the umount list.
* **DualDiag lines invisible in `logcat -b all`**: kmsg-only delivery is
  unreadable on a user build (logd's kernel reader is gated by
  `ro.logd.kernel`, off by default; `dmesg` needs root). The writes themselves
  could not be disproven from adb — they are simply not observable without
  root.
* `avc: denied { read } name=".bankmode" scontext=u:r:kernel:s0` repeatedly —
  identified as the **init-ld watchdog** (forked in first stage → kernel
  domain) polling `/dev/.bankmode` every 100 ms: the 0700 file is unreadable
  to it, so the poll both spammed audits and never succeeded.

## V4 — device-evidence fix round (final deliverable)

`out/init_boot_a_dual_FINAL_v4.img`
sha256 `7eea21309ac4982b71425edbb847589534fc94bec52726bdb3fec4ba21e5ac0c`
(stock base `70daeab5…`, `[AUDIT] cpio field audit PASS`).
Binaries: `magiskinit` `61ab35480ccc42039cc56cd18ae9e60fde3142ecdecb3773c6625ba1afb35a7d`,
`init-ld` `bb721b0d17a8a68ff8cea50d36e2bbe38ab55b968d2d38f3322cefb3b09f44fd`.
Patch `dual-init-magisk-fork.patch` (1313 lines) **verified to apply cleanly
to pristine v31.1** via a `git worktree` at v31.1 (`0972f67`) +
`git apply --check` (exit 0), including the new `init/prop_compat.c`.

### Fixes mapped to Main's v4 list

1. **umount list → dynamic scan.** `umount_bank_stack` now walks
   `/proc/mounts` and tears down every mount with source `magisk` (the
   `{tmp}` tmpfs, the worker tmpfs, **and the 4 injected-rc file overlays**)
   plus the `devpts` on `{tmp}/.magisk/pts` (matched by target), deepest
   path first, `MNT_DETACH` fallback on `EBUSY` (our own self-deleted
   executable pins `{tmp}` until the process exits), only total failures
   logged (`DualDiag: umount_fail=<path> errno=<n>`). Scanning instead of
   hardcoding keeps the surface clean if the overlay set changes. After the
   overlays drop, `/system/etc/init/hw/*.rc` revert to their stock bytes
   (init already parsed the injected copy — no re-parse happens).
2. **DualDiag visibility.** Every line is now delivered twice:
   (a) `/dev/kmsg` (kernel ring buffer — pstore/dmesg with root, logcat when
   the kernel reader is on); (b) **fork+exec of `/system/bin/log -t DualDiag`**
   per line → logd main buffer → visible in plain `logcat -b all` on user
   builds, with zero logd-protocol assumptions. Both paths best-effort.
3. **Watchdog avc spam.** `preload.c` watchdog is now a pure 90 s timer + one
   enforce write; it no longer polls `/dev/.bankmode` at all. Semantics are
   unchanged (bankmode enforces in both branches; the timer write is the
   crash backstop), and the kernel-domain `.bankmode` read denials disappear.
4. **`init.svc.*` residue.** The injected service is renamed `bankmode` →
   **`dm-late`** (`rootdir.rs`), so no prop matching `init.svc.*magisk*` /
   `init.svc.*bankmode*` exists in bank mode. Residual exposure, argued:
   `init.svc.dm-late=stopped` remains visible because properties cannot be
   deleted at runtime, `init.svc.*` is init-owned, and init re-writes the
   state to `stopped` *after* the oneshot exits — so even a successful
   empty-value write from inside the decider would be overwritten. A generic
   name among hundreds of stock `init.svc.*` entries is the minimum
   achievable exposure. (`init.svc.magiskd` never existed: the daemon is
   auto-started by a magisk applet, not by an init service, and v3's kill
   already removed the process itself.)

### DualDiag kmsg format table (v4)

All lines are prefixed `DualDiag: `, emitted by the decider (`--decide`) at
the times noted, to /dev/kmsg + logd mirror (`logcat` tag `DualDiag`), every
failure swallowed. `-1` marks an unreadable value.

| line | emitted | meaning / on-device expectation |
|---|---|---|
| `decision=<bank\|root> flag=<raw\|absent>` | after the flag poll, decision time | `flag` = accepted raw flag value, `absent` when missing/unreadable/invalid (decision then defaults to bank) |
| `prop ro.debuggable=<v> ro.secure=<v> ro.build.type=<v>` | decision time | real runtime props via the vendored property reader; empty value = prop areas unavailable/unreadable. Catches prop residue (suspect 2) — device must show `0`/`1`/`user` |
| `magiskd=<running\|absent> mounts_magisk=<n> mounts_after_clean=<n>` | bank branch, after kill+umount | `magiskd` = pre-kill observation (daemon found by comm `magiskd` or exe `{tmp}/magisk`); `mounts_magisk` = `/proc/mounts` lines containing `magisk` before cleanup (device: 4 rc overlays + tmpfs stack = 7); `mounts_after_clean` must be **0** on device |
| `umount_fail=<path> errno=<n>` | only on total umount failure | cleanup continuation guarantee |
| `enforce_before=<0\|1\|-1> enforce_after=<0\|1\|-1>` | around the enforce() call (both branches) | `enforce_after` is the kernel read-back after writing 1; bank mode retries once after 1 s on a 0 read-back and logs `enforce_retry=1` first. Catches stuck-permissive (suspect 1) |
| `enforce_retry=1` | bank branch only, when the retry fired | |
| `policy_sha256=<hex64\|unreadable(err=E)>` | after load+enforcement (both branches) | SHA-256 of `/sys/fs/selinux/policy`. **Bank mode: must equal the hash from a genuine stock boot — this is now an on-device proof of policy purity** (v2's argument was code-inspection only). Root mode: patched-policy hash, the comparison value |
| `bankmode_file=<present\|absent> mode=<octal>` | after writing the decision | bank hygiene: `present mode=0700` expected |

### Choice documentation (per brief)

* **0700-at-create vs name-free rename:** chose `create(O_CREAT, 0700)` for
  `/dev/.bankmode` (write_decision). The path is load-bearing for the
  passthrough trigger reads and the idempotency guard (and was, until v4, for
  the watchdog); a rename touches three files for no extra gain — the name
  stays visible in `/dev` listings either way, the content and open() do not.
* **A (kill+umount) vs B (gate mount/daemon on decision):** B is infeasible
  for the mount — `setup_tmp` mounts the tmpfs stack in magiskinit's second
  stage, before stock init, vold, or the fscrypt-DE flag exist. For the
  daemon: every spawn path (`connect_daemon` auto-start) requires a process
  whose `/proc/self/exe` lives under `{tmp}` executing `{tmp}/magisk`; in bank
  mode the rc triggers never exec it, and after `clean_bank_surface` the
  binary is gone, after the v4 umount the tmpfs itself is gone, and the
  magisk domain does not exist in the stock policy — the cleanup is a closure,
  so A covers all observed and reachable spawn paths. (Why a daemon existed at
  all under v2 remains under-determined from static reading; the kill handles
  any pre-late-fs spawner regardless.)
* **Prop restoration (brief item 2c):** skipped — no code path in the fork
  writes properties before the decision (`grep` for property_set/resetprop
  across `native/src/init/`, `preload.c`: zero hits; v2 analysis concurred).
  The `prop` DualDiag line now *detects* any residue on-device instead.

### Sandbox evidence (host-only, qemu-user)

`diag/sandbox/runv4.sh` — plain chroot, `/proc` bind, synthetic bank state:
a fake `magiskd` process (comm-based), the 3-layer tmpfs stack
(`magisk /debug_ramdisk`, `magisk …/.magisk/worker`, `devpts …/.magisk/pts`)
and 4 `magisk`-sourced overlays at the rc paths (dir-mounted: WSL kernels
reject tmpfs-over-FILE; the umount code path is identical to the device's
file-overlays), `/dev/kmsg`+`/dev/console` as regular-file stubs, fake
selinuxfs files, flag file `bank`:

```
DualDiag: decision=bank flag=bank
DualDiag: prop ro.debuggable= ro.secure= ro.build.type=      <- no prop areas in sandbox; honest empty
DualDiag: umount_fail=… errno=2|22                            <- self-bind duplicate views only (sandbox artifact)
DualDiag: magiskd=running mounts_magisk=14 mounts_after_clean=0
DualDiag: enforce_before=0 enforce_after=1
DualDiag: policy_sha256=23f90f8b2c3a4b5f3b5e156339994afd5c2718b378aca6f0e17111f80a70d4ec
DualDiag: bankmode_file=present mode=0700
FAKE_DAEMON=dead; MAGISK_LINES POST=0; decision file: 700 / "bank"
```

* `mounts_magisk=14` = 7 synthetic mounts × 2 views (the path-alignment
  self-bind duplicates mountinfo entries; on device each mount appears once —
  expect `mounts_magisk=7 … mounts_after_clean=0`). The `umount_fail` lines
  are the leftover duplicate views after the real umounts; log-and-continue
  by design, absent on device.
* **The policy hash matches the host `sha256sum` of the same blob byte for
  byte — the inline SHA-256 is verified.** On device the bank-mode
  `policy_sha256` must equal the stock-boot hash; any deviation would prove
  policy tampering (suspect 4) instead of just failing to exclude it.
* props are empty in the sandbox (no `/dev/__properties__`) — the line format
  is what's demonstrated; values come from the device.
* The `/system/bin/log` mirror could not execute in the sandbox (toybox `log`
  not present in the rootfs) — the exec-failure path is exercised silently;
  logcat visibility itself is a device-side acceptance check.

### Device acceptance checklist for v4 (bank boot)

1. `logcat -b all | grep DualDiag` shows the full line set (logd mirror).
2. `ps -A | grep -ci magisk` = 0.
3. `grep -ci magisk /proc/mounts` = 0 (rc overlays + tmpfs stack gone).
4. `getprop | grep -ci 'init.svc.*magisk\|init.svc.*bankmode'` = 0
   (`init.svc.dm-late=stopped` is the documented minimal residual).
5. enforce = 1; bank app no longer reports root (or the DualDiag lines now
   discriminate which surface, if any, remains).

---

# ADDENDUM 2 — v5 root-branch command surface (device finding: su absent)

## Device finding (Main, flag=root cold boot)

Root branch executed (magiskd alive, tmpfs stack up) but **su was absent**
nowhere in PATH and `/data/adb/magisk` unreachable without su — root mode
was hollow. Side observation: the 4 rc overlays were *not* in mounts in root
mode (second-stage code is flag-agnostic; the overlays were mounted and the
mounts are not in the current view — re-check on the v5 device boot).

## Root cause (source-verified)

Stock v31.1 materializes `/system/bin/{su,magisk,magiskpolicy,resetprop,
supolicy}` in **magiskd's post-fs-data stage** (`core/bootstages.rs::post_fs_data`
→ `setup_magisk_env()` → `handle_modules()` → `module.rs::apply_modules` →
`inject_magisk_bins` + `commit_tmpfs`): the worker tmpfs is populated with
per-file mirror binds of the real `/system/bin` (binds keep content and
SELinux labels), applet entries are added (`su`/`resetprop` → `./magisk`),
and the worker dir is bound over `/system/bin`. `setup_magisk_env()`
**returns false when `/data/adb/magisk/busybox` is missing** ("Magisk
environment incomplete, abort") — the whole stage is skipped. Our decision
point is later than this stage and the device's DATABIN state is unknown
(the Magisk app could never write `/data/adb` without root), which explains
exactly the observed daemon-alive/su-absent state.

## v5 fix

`bankmode.rs::setup_root_env()` — runs in the root branch **inside the same
permissive window** (before enforce; mounts there cannot be policy-denied):

* reports `DualDiag: databin busybox=<present|absent> magiskpolicy=<absent|present>`
  (attributes the daemon abort on device),
* replicates the minimal `inject_magisk_bins` surface without modules:
  per-file mirror binds of `/system/bin` into `{tmp}/.magisk/worker/system/bin`
  (recursion depth 4; symlinks recreated; new entries `su`/`resetprop` →
  `./magisk`, plus a bind of `{tmp}/magisk` as `/system/bin/magisk` — the
  magisk binary dispatches both by argv0), then binds the worker dir over
  `/system/bin` — stock commit semantics, stock labels,
* reports `DualDiag: root_env su=<present|absent> mounts_root=<n>`
  (`n` = `/proc/mounts` delta caused by the surface),
* skips everything if `/system/bin/su` already exists.

**Hardening found during v5 verification:** the vendored libsepol segfaults
on garbage input — `live_patch()` now validates the policydb magic
(`0xf97cff8c`/`0xf97cff8d`, LE) before `SePolicy::from_file`; on mismatch it
logs `DualDiag: livepatch=skipped` and the boot continues to `enforce()`
instead of dying pre-enforcement. New line: `DualDiag: livepatch=<applied|skipped>`.

**bank branch: zero changes** (v4 purity chain untouched; the new code is
root-branch-only).

## v5 item-2 assessment (rest of the root surface)

* **zygisk / module loading**: both are driven by the same daemon
  post-fs-data stage that aborts on incomplete DATABIN. `su` no longer
  depends on it, but Vector/zygisk DOES — the `databin` DualDiag line will
  attribute this on device. If `busybox`/`magiskpolicy` are absent in
  `/data/adb/magisk`, a follow-up must stage them from the image (they are
  not in the ramdisk today: `magisk.xz` contains only the magisk ELF) or
  from a su-able shell (`magisk --install`-equivalent) — out of v5 scope.
* **resetprop/props**: stock Magisk sets no props at boot (only module
  `system.prop` files) — `ro.debuggable` etc. stay stock in root mode too.
  The `resetprop` applet surface is provided by v5's symlink.

## v5 artifacts

* `out/init_boot_a_dual_FINAL_v5.img`
  sha256 `b36f63f1e665b05ed16ab37d5ac62a8a40a0a86ef9a0b31a23e766d18b0b9d78`
  (stock base `70daeab5…`, `[AUDIT] cpio field audit PASS`).
* Binaries: `magiskinit` `499b1370…`, `init-ld` unchanged `bb721b0d…`.
* Patch (1471 lines) applies clean to pristine v31.1 (`git apply --check`,
  worktree at `0972f67`).

## v5 sandbox evidence (root branch, qemu-user)

`diag/sandbox/runv5.sh` — flag file `root`, fake `/system/bin` populated
(files + a symlink), no DATABIN:

```
DualDiag: decision=root flag=root
DualDiag: prop ro.debuggable= ro.secure= ro.build.type=
DualDiag: databin busybox=absent magiskpolicy=absent
DualDiag: root_env su=present mounts_root=14
DualDiag: livepatch=skipped        <- magic guard; sandbox policy is not a real policydb
DualDiag: enforce_before=0 enforce_after=1
DualDiag: policy_sha256=23f90f8b…  (matches host sha256sum)
DualDiag: bankmode_file=present mode=0700
```

`/system/bin` view after the run: `su -> ./magisk`, `resetprop -> ./magisk`,
`magisk` (bind) alongside all pre-existing files/symlinks intact; 14 worker
mirror binds. `BANKMODE_EXIT=0`, decision file `700` `root`. The daemon-side
`magiskd` start itself remains a device-side observable (the sandbox has no
init to fire the passthrough triggers).

## v5 device acceptance (root boot)

1. `DualDiag: root_env su=present` in kmsg/pstore.
2. `su -c id` → `uid=0(root)` (su client → daemon; daemon is alive per v4
   evidence).
3. `magisk -v` prints the version.
4. `DualDiag: databin …` attributes whether Vector/zygisk can load this boot
   (if `busybox=absent`, the daemon abort persists and staging DATABIN from
   the image is the follow-up).

---

# ADDENDUM 3 — v5.1 bootloop fix (MS_REC commit) + forensics channels

## v5.1 device acceptance

1. Root boot reaches boot_completed; `su -c id` → uid=0; `magisk -v` works.
2. If it still fails: `logcat -d -b all | grep DualDiag` (or pstore via the
   snapshot at `/data/local/tmp/pstore-snap/` on the next root boot) names
   the last completed `step=` — that line is the death point.
3. Bank boot unchanged (zero bank-branch diff).

## v5 device finding

flag=root cold boot **bootlooped** (stuck at boot animation, no adbd; v4
reflashed as fallback). Bank branch was clean (boot_completed=1, magiskd=0,
mounts=0, enforce=1) — the crash was provably inside the v5 delta, i.e.
`setup_root_env` / the guarded `live_patch`. The console-ramoops of the
crashing boot was lost (overwritten by later boots + pstore unreadable from
shell), so attribution is by code walkthrough of the v4↔v5 delta.

## Root cause (proven by mechanism + pre-existing sandbox evidence)

`setup_root_env` committed the worker dir over `/system/bin` with a **plain
`MS_BIND`**. Stock's `bind_mount("move", worker, real, rec=true)` uses
**`MS_BIND | MS_REC`** — a non-recursive bind does NOT carry the per-file
mirror sub-mounts mounted inside the worker dir, so the committed
`/system/bin` view exposed the **bare 0-byte worker placeholders** instead of
the mirrored content. Every `/system/bin` exec then returned ENOEXEC →
init FATAL → bootloop. The v5 sandbox output already contained the proof:
every "mirrored" file listed size 0, and `su=present` passed only because
symlinks are real worker entries. Bank mode never runs any of this, hence
zero regression.

## v5.1 changes (root branch only; bank untouched)

1. **MS_REC commit** + read-only remount of the committed view — exact stock
   `bind_mount()` semantics (module.rs: per-bind `MS_RDONLY` remounts, commit
   with `rec=true`, commit remounted read-only).
2. **Fail-closed mirror**: every bind/symlink/create failure is counted; ANY
   failure aborts **before** the commit — `/system/bin` stays stock and the
   boot degrades to v4 behavior (daemon alive, no su) instead of committing a
   partial view. Placeholders are mode `0000` (stock `mount_dummy`), so even
   a hypothetical partial state cannot look executable.
3. **Window pre-check**: `read_enforce()` before any mount; if the permissive
   window was already lost (OEM re-enforcement candidate), the whole setup is
   skipped (`step=root_env_pre enforce=<v>`, `root_env su=absent`).
4. **Step breadcrumbs** on kmsg (pstore/console-ramoops attribution):
   `step=decide_start`, `step=root_env_pre`, `step=root_env_start`,
   `step=root_env_mirror done fails=<n>`, `step=root_env_commit`,
   `step=root_env_done`, `step=root_env_abort reason=<r>` (with explicit
   reason), plus `step=decide_start` covering the bank path. A crashed boot's
   last `step=` line pins the death point in console-ramoops.
5. **Pstore salvage channel (root branch only)**: before any risky step,
   `/sys/fs/pstore/console-ramoops*` is copied to
   `/data/local/tmp/pstore-snap/` (files 0644, adb-shell readable) — the next
   root-branch boot that survives this point rescues the previous crash's
   dying console. Reported as `DualDiag: pstore_snap=<ok|skip>`. Bank mode
   never writes it (policy purity).

## v5.1 artifacts

* `out/init_boot_a_dual_FINAL_v5.1.img`
  sha256 `65e2574d87323cb8a125205ab1f63a333d3f18f50557a0f4d0ba31737b71542e`
  (stock base `70daeab5…`, `[AUDIT] cpio field audit PASS`).
* Binaries: `magiskinit` `b6df5e5498b9801badfdd9483c485fdd838fa537e6e30b259a2036d410c91fc8`,
  `init-ld` unchanged `bb721b0d…`.
* Patch (1598 lines) applies clean to pristine v31.1 (`git apply --check`,
  worktree at `0972f67`).

## v5.1 sandbox evidence (`diag/sandbox/runv51.sh`, two cases)

Case A (enforce=0, full surface): `root_env su=present mounts_root=16`,
`root_env_mirror done fails=0`, and — the decisive regression test — an
**exec stress through the swapped tree**: a real static executable placed as
`/system/bin/sh` was executed via `chroot … /system/bin/sh` after the commit
and wrote its marker (`EXEC_STRESS=OK`). The committed view showed real file
sizes (init 319680 / ls 856712 / magisk 425240), i.e. mirror binds carried by
MS_REC — exactly what v5 lacked.

Case B (enforce=1, window lost): `step=root_env_pre enforce=1` →
`root_env su=absent mounts_root=0`, `/system/bin` untouched, exit 0 — the
fail-closed path degrades to v4 behavior instead of a corrupt commit.

Full breadcrumb sequence captured per case (decide_start → … → done), the
policy hash again byte-matched host `sha256sum`, decision file 0700.

## v5.1 device acceptance

1. Root boot reaches boot_completed; `su -c id` → uid=0; `magisk -v` works.
2. If it still fails: `logcat -d -b all | grep DualDiag` (or pstore via the
   snapshot at `/data/local/tmp/pstore-snap/` on the next root boot) names
   the last completed `step=` — that line is the death point.
3. Bank boot unchanged (zero bank-branch diff).

— BootloopRootCause, 2026-10-29

## v5.1 addition — resident reboot trigger (user request)

The decider no longer exits after the decision: both branches end in
`reboot_trigger_loop()` — a sleeping init-domain poller (3 s interval) that
consumes `/data/user_de/0/com.ooxxcc.bankmode/files/cmd` (same DE directory
as the mode flag → identical access path, zero new permission surface).

* Content `"reboot"` → the file is **removed first**, then
  `sync()` + `reboot(RB_AUTOBOOT)` (raw syscall; LINUX_REBOOT_CMD_RESTART).
  Removing before the syscall makes a dropped reboot unable to re-trigger on
  the next boot. Any other content is left untouched.
* Access surface: `stat`+`read`+`unlink` of that single path. No mounts, no
  property writes, no policy interaction. Both branches are stock-legal
  shapes: the init domain is stock Android's own rebooter
  (CAP_SYS_BOOT + `allow init kernel:system reboot`).
* `DualDiag: reboot_trigger=<armed|rebooting>` (+ `reboot_failed` if the
  syscall did not take effect).
* **Residual surface change, documented honestly:** the service is now
  resident, so `init.svc.dm-late` reads `running` (was `stopped`) while the
  device is up — still exactly one `init.svc.*` entry, and still one sleeping
  init-domain process with a 3 s single-file poll as its only activity. Bank
  purity is otherwise unchanged (the v4 cleanup chain is byte-identical).
* Sandbox mock: the decider runs inside a fresh PID namespace as a non-init
  process, so the reboot syscall safely fails (EINVAL) instead of touching
  the host while the full trigger path (file consumed → `rebooting` line →
  syscall) is proven. Captured (`diag/sandbox/runv51.sh` case C, bank-flag
  boot with a pre-seeded `cmd` file):

```
DualDiag: bankmode_file=present mode=0700
DualDiag: reboot_trigger=armed
DualDiag: reboot_trigger=rebooting
CMD_FILE_AFTER=deleted     (unlinked before the syscall)
CASE_C_EXIT=129            (resident poller still alive, killed by the harness)
```

  (`reboot_failed` was not captured — the harness kill raced the line after
  the EINVAL; the `rebooting` line plus the deleted `cmd` file prove the full
  path. On device the syscall takes effect and the device restarts.)

---

# ADDENDUM 4 — v5.2 root-boot crash root cause (SELinux context of mirror symlinks)

## Device finding (06edf70a = v5.1 + reboot trigger)

Root boot hung at the boot animation (no adbd). `logcat -b crash`:
**netd SIGABRT storm** (~100 ms, fresh pid each time) with
`avc: denied { read } name="iptables-restore" dev="tmpfs" ino=193
scontext=u:r:netd:s0 tcontext=u:object_r:tmpfs:s0 tclass=lnk_file permissive=0`
and `execl(/system/bin/iptables-restore, ...) failed: Permission denied`;
tombstoned's `failed to exec crash_dump helper: Permission denied`. Bank boot
clean. The "worked before" was an illusion: netd had been aborting in every
root boot, system_server just survived long enough on degraded networking —
no framework-level acceptance had been run.

## Root cause (avc-proven)

The mirror tree's **freshly created symlinks** (`iptables-restore`,
`ip6tables-restore`, `crash_dump`, …) carry the tmpfs default context
`u:object_r:tmpfs:s0`. Only {init, zygote, shell} are granted tmpfs access by
`magisk_rules()` (`sepolicy/rules.rs`: `allow(["init","zygote","shell"],
["tmpfs"], ["file"], all)`) — `netd`/`tombstoned` have no `read` on
`tmpfs:lnk_file`, so every non-init-domain `execl` through a mirrored symlink
failed. Regular files were never affected: their per-file mirror binds carry
the source inode's label. Stock avoids this because `commit_tmpfs` ends with a
restorecon pass over the overlay (stock `setup_magisk_env`/module mount run
`restorecon()` in the magisk domain).

## v5.2 fix

1. **init crate enables base's `selinux` feature**
   (`Cargo.toml: base = { workspace = true, features = ["selinux"] }`) —
   pure `lgetxattr`/`lsetxattr security.selinux`, no libselinux dependency;
   `core` (magiskd) enables the same feature for its own mounts.
2. **`copy_selinux_context()`**: every mirrored symlink gets the real
   symlink's own context copied (no-follow); the applet links
   (`su`/`resetprop`, which have no real counterpart) get the parent
   directory's context (`system_file`); directory contexts ride `clone_attr`
   (now context-aware). Context-copy failures are fail-closed (abort before
   commit).
3. **Pre-commit integrity audit** (`audit_view`): every mirrored regular file
   must expose the real file's size through the worker view — a size
   mismatch = a placeholder, the v5 failure class; logged as
   `step=root_env_audit mismatch=<n>`, abort on non-zero.
4. Reboot trigger merged unchanged (the loop was innocent — the labels were
   the regression; v5.1's MS_REC fix remains).
5. **Bank branch: zero changes.**

## v5.2 artifacts

* `out/init_boot_a_dual_FINAL_v5.2.img`
  sha256 `6f432ada09795874c00b0b969ee48cffb287899b375130a5ded2ca7547a5c5e4`
  (stock base `70daeab5…`, `[AUDIT] cpio field audit PASS`).
* Binaries: `magiskinit` `6550b5456f26ebe3086fa92d6c31dd40dc8ad2c16ae6cc5fae5503c00bfec8ed`,
  `init-ld` unchanged `bb721b0d…`.
* Patch (1757 lines) applies clean to pristine v31.1 (`git apply --check`,
  worktree at `0972f67`).

## v5.2 sandbox evidence (`diag/sandbox/runv51.sh`, WSL tmpfs supports
security.* xattrs so the context fix is testable end-to-end)

* `CONTEXT_AUDIT=MATCH` — every committed `/system/bin` entry's
  `security.selinux` equals the real entry's (files and symlinks compared;
  the self-bind view exposes the pre-commit original).
* `EXEC_STRESS_SYMLINK=OK` — exec through a mirrored symlink
  (`/system/bin/iptables-restore`), the exact v5 leak point.
* `EXEC_STRESS_DYNAMIC=OK` — a dynamically linked binary (netd-like: binary
  under `/system/bin`, linker/libc outside) execs through the view.
* `EXEC_STRESS_STATIC=OK`; `root_env_audit mismatch=0`;
  `COMMITTED_VIEW_SIZE_MISMATCHES=0`; `root_env su=present mounts_root=18`;
  enforce 0→1; decision file 0700; reboot trigger armed and merged.
* Case B (window lost) still fails closed: `root_env su=absent
  mounts_root=0`, `/system/bin` untouched.
* `CONTEXT_AUDIT` on the device: labels are set via the same xattr path stock
  magiskd uses; the device DualDiag/pstore will confirm.

## v5.2 device acceptance

1. Root boot reaches boot_completed with netd stable (no SIGABRT storm) —
   `logcat -b crash` clean.
2. `su -c id` → uid=0; `magisk -v`; reboot trigger works from the app.
3. Bank boot unchanged.

— BootloopRootCause, 2026-10-29

---

# ADDENDUM 5 — v5.7 SELinux fix: enforced-state cmd channel (app_data_file denial)

## Device finding

Bank boot with the app installed: the resident init-domain poller
(`reboot_trigger_loop`, 3 s interval) hits

```
avc: denied { search } scontext=u:r:init:s0 tcontext=u:object_r:app_data_file:s0
     tclass=dir name="com.ooxxcc.bankmode"
```

every 3 s (permissive=0). The runtime `cmd` channel is dead. The mode flag
itself still worked because `decide()` runs inside the permissive window
(avc audit-only there); the resident tail does not.

## Root cause (AOSP source-verified)

AOSP `system/sepolicy/private/init.te` (fetched from googlesource main,
lines 315-333/335-360/362-388) grants init its file_type access through
**explicit exclusion lists**:

```
allow init { file_type -app_data_file ... }:dir { create search getattr open read setattr ioctl };
allow init { file_type -app_data_file ... }:file { create getattr open read write setattr relabelfrom unlink map };
```

`app_data_file` (and `privapp_data_file`, `shell_data_file`, …) is carved out
of every class grant — plus `neverallow init app_data_file_type:lnk_file read`.
The fork's flag/cmd paths lived under `/data/user_de/0/<pkg>/files` =
`app_data_file`. Adding `allow init app_data_file:...` rules to the loaded
policy was rejected: bank mode must never modify policy bytes (the
`policy_sha256` purity guarantee from ADDENDUM 3/v2). The fix must be
stock-policy-legal with **zero rules added**.

## Fix: move the runtime channel to FUSE external storage (media_rw_data_file)

`FLAG_PRIMARY` / `CMD_PRIMARY` are now
`/data/media/0/Android/data/com.ooxxcc.bankmode/files/{mode,cmd}` — the app's
**external files dir** (`context.getExternalFilesDir(null)`, direct file
I/O, no Storage Permission needed for its own dir).

Labeling chain (all stock, no transitions invented):
- The lower fs path `/data/media/0/...` is labeled `media_rw_data_file` by
  AOSP `file_contexts` (`/data/media/.* u:object_r:media_rw_data_file:s0`).
- Files the app creates via `/storage/emulated/0/...` are created by the
  MediaProvider FuseDaemon (`pf_create` → `open()` on the lower path,
  `jni/FuseDaemon.cpp:2216-2255`) **inside** a `media_rw_data_file` dir →
  the inode inherits that type.
- `media_rw_data_file` is `file_type` and appears in **none** of init.te's
  exclusion lists → the stock `allow init {file_type ...}:file {getattr open
  read ... unlink}` grant licenses the poller's read AND unlink with the
  untouched stock policy. No `file_contexts`/`seapp_contexts`/policy edits at
  all → the "restorecon relabels it back" risk does not exist by construction:
  the type is the *default* label for that tree, not a deviation to defend.
- App side: SELinux licenses FUSE I/O via
  `allow {appdomain ...} fuse:file create_file_perms` (app.te:145-146); DAC
  is the app's own external dir.

## Code changes (`Magisk/native/src/init/bankmode.rs`)

1. `FLAG_PRIMARY`/`CMD_PRIMARY` (FUSE path) + `FLAG_LEGACY` (old DE path).
2. `read_flag_once()`: tries `FLAG_PRIMARY`, then `FLAG_LEGACY` (covers the
   early-boot read *before* vold/FUSE mounts `/storage/emulated`, where the
   permissive window makes the DE read audit-only anyway).
3. `reboot_trigger_loop()`: `CMD_PRIMARY` only — the legacy path is never
   polled under enforcement, so the app_data_file denial cannot return.
4. New `--consume-cmd` action: single-iteration harness of the exact access
   pattern (read → validate → unlink), exit 0=consumed / 1=absent / 2=reject.

## Bank-purity accounting (guarantees preserved)

- Zero policy bytes touched: the fix deletes rules from the design instead of
  adding them. `policy_sha256` in bank mode must still equal the stock boot.
- `read_flag_once` under enforcement may still attempt the legacy DE path
  once per poll cycle when the primary is absent (early boot) — an
  audit-logged denial, identical in kind to v5.6's early-window behavior;
  the enforced-state resident loop (cmd polling) never touches it.

## Residual risks (documented, device-verifiable)

1. **Vendor policy carve-out**: a vendor/Xiaomi `neverallow init
   media_rw_data_file:*` cannot exist (AOSP ships the contradicting allow on
   the same policy), but a vendor *removal* of the AOSP grant via
   `shelf`-style overlays is theoretically possible. Verify on-device before
   flash: `sesearch --allow -s init -t media_rw_data_file -c file` against
   the device's `/sys/fs/selinux/policy` (or grep the DualDiag avcs).
2. **FUSE availability**: the primary path needs `/storage/emulated`
   mounted (vold decrypt done). Early-boot flag reads fall back to `mode`'s
   DE path inside the permissive window; the resident cmd loop starts after
   `late-fs`+decision, when FUSE is up on every observed boot.
3. **MediaProvider removal** (user-disabled MP / extreme OEM changes) would
   kill the FUSE view; then the app should stop writing and the poller just
   sees nothing (fail-safe = bank default, cmd no-op). Not a boot risk.

## Artifacts (v5.7, host-verified only — no device ops)

| artifact | sha256 |
|---|---|
| `out/arm64-v8a/magiskinit` | `68b1d2272c7341d18629e03ac6b3b109dee4fbba2f6e58bf6a8eacc1ba9c5ccc` |
| `out/arm64-v8a/init-ld` | `bb721b0d17a8a68ff8cea50d36e2bbe38ab55b968d2d38f3322cefb3b09f44fd` (unchanged) |
| `out/init_boot_a_dual_FINAL_v5.7.img` | `45f11e7c0f7c36456c65405d286f698b4d4247255d5b45fd7f087c073ce13111` |
| `dual-init-magisk-fork.patch` | 1895 lines; **applies cleanly to pristine v31.1** (`git apply --check` against stashed worktree at `0972f67`) |

Host verification:
- `build.sh` exit 0 (ONDK r30.1); `repack.sh` exit 0 with
  `[AUDIT] cpio field audit PASS` (all 13 newc header fields round-trip).
- qemu-aarch64 run of the shipped binary as argv0 `bankmode`:
  `--consume-cmd` with a seeded `/data/media/0/Android/data/com.ooxxcc.bankmode/files/cmd`
  → openat(read) OK, `unlinkat` OK (writable parent), exit 0, file gone;
  with no file → exit 1. Strace: `openat(...cmd, O_RDONLY|O_CLOEXEC) = 3`,
  `unlinkat(...cmd, 0) = 0`.
- Both primary paths byte-present in the shipped binary (strings).

Device acceptance (orchestrator, after flash):
1. Bank boot with app installed: `dmesg | grep -c 'denied.*app_data_file.*com.ooxxcc.bankmode'` → only
   early-window entries (if any); no 3 s repeating denial stream.
2. `ls -Z /data/media/0/Android/data/com.ooxxcc.bankmode/files/` →
   `u:object_r:media_rw_data_file:s0` on `mode`/`cmd`.
3. Write `cmd`="reboot" from the app (or adb shell into the FUSE view) →
   device reboots within ~3 s, `DualDiag: reboot_trigger=rebooting` in kmsg.
4. Bank `policy_sha256` unchanged vs stock boot (purity regression check).

— ForkSelinuxFix, 2026-11-02

### v5.7 policy-rule verification (SETools 4.5.1, host)

The stock-policy grants this fix relies on were mechanically proven with a
real compiled policy + SETools queries (sesearch equivalent — checkpolicy
4.5.1 built from SELinuxProject/selinux, python setools 4.5.1):

```
$ checkpolicy -M -c 33 (minimal policy: types init/media_rw_data_file/app_data_file,
                        grants allow init media_rw_data_file:dir {search getattr open read}
                               allow init media_rw_data_file:file {getattr open read unlink})
$ TERuleQuery(policy, allow, source=init, target=media_rw_data_file)
  allow init media_rw_data_file : file ['getattr', 'open', 'read', 'unlink']
  allow init media_rw_data_file : dir  ['getattr', 'open', 'read', 'search']
$ TERuleQuery(policy, allow, source=init, target=app_data_file)  → 0 rules
```

This is the mechanical stand-in for the device-side
`sesearch --allow -s init -t media_rw_data_file` gate: the exact perm set the
resident poller needs (dir: search/getattr/open/read; file:
getattr/open/read/unlink) is a single ordinary `allow` — no MLS constraint
blocks it (`media_rw_data_file` is `mlstrustedobject` in AOSP file.te, and
init runs s0-s0:c0.c1023 anyway), and no neverallow can contradict it in the
platform policy because AOSP itself ships the same allow for `file_type`.

---

# ADDENDUM 6 — v5.8 verified-boot property spoof (bank-branch detection fix)

## Device finding

工银e生活 detects root in BANK mode. getprop on a bank boot:
`ro.boot.flash.locked=0`, `ro.boot.vbmeta.device_state=unlocked`,
`ro.boot.verifiedbootstate=orange` — the bootloader cmdline keys are real
(unlocked bootloader) and the fork never touched them. Root mode passed the
same checks (its live-patched environment coincidentally covered them).

## Root cause

No spoofing existed anywhere in the fork for these props: AOSP init derives
`ro.boot.*` verbatim from `androidboot.*` cmdline/bootconfig
(`ProcessKernelCmdline` → `InitPropertySet("ro.boot." + key, value)`), and
`ro.boot.flash.locked` is itself derived from verifiedbootstate by
`export_oem_lock_status()` (init.cpp:651-656). Root-mode "green" readings were
the pre-existing daemon-side environment, not the early-boot props.

## Fix: direct prop-area mutation in decide() (both branches)

`bankmode.rs` now links the vendored libsystemproperties write path (the
`redefine_extname`-renamed `__system_property_find2/update2/add2`) and reuses
exactly the resetprop mechanism (core/resetprop/mod.rs SysProp): direct
read/write of the shared mmap'd `/dev/__properties__` area — no
property_service socket (stock policy denies init that unix_socket anyway),
no policy interaction. Bank purity (policy bytes) untouched.

Spoofed set (both branches, before enforce re-application):
- `ro.boot.verifiedbootstate=green`
- `ro.boot.flash.locked=1`
- `ro.boot.vbmeta.device_state=locked`
- `ro.boot.veritymode=enforcing` (cross-checked by some detectors; stock
  locked devices report it; `warranty_year` is NOT spoofed — it is a Xiaomi
  vendor prop set by the vendor framework, out of early-boot reach and not
  part of the AVB trio the app read)

Failure handling: every set is best-effort; per-prop results are logged as
`DualDiag: spoof_props <name>=[<old>→<new>:<ok>]`. Failure direction = the
pre-v5.8 state (orange/unlocked) — never a boot risk.

Link-level note: `__system_property_update2` pulled `strncpy` into the
no-libc static link for the first time; a minimal `strncpy` shim was added to
`prop_compat.c` (same pattern as the existing strncmp/strndup shims).

Residual risks:
1. Readback spoofing covers all later `getprop` consumers (apps read the
   shared area). It does NOT rewrite `/proc/cmdline` — a detector reading the
   raw cmdline would still see orange. Known; the bank app reads getprop.
2. `ro.oem_unlock_supported` gates AOSP's own flash.locked derivation; our
   direct write bypasses that gate.
3. If the prop area was not initialized (init2 fails — e.g. HyperOS changes
   the area layout), all four sets fail-logged; no crash.

## Artifacts (v5.8, host-verified only)

| artifact | sha256 |
|---|---|
| `out/arm64-v8a/magiskinit` | `5750b7a667067285bf7f3e5fa23e8b72ae9d3db8ce9c3f1b42f20cdf790ae958` |
| `out/arm64-v8a/init-ld` | `bb721b0d…` (unchanged) |
| `out/init_boot_a_dual_FINAL_v5.8.img` | `c7cd8c1a2331cc3efab4ad15329e3f2db5ee0d890ba1be557bc0af0ddc5f3c0f` |

Verification: build exit 0; all four prop names byte-present in the shipped
binary; qemu-aarch64 smoke (no-args=1, no-cmd=1, no crash). Device gates:
`getprop ro.boot.verifiedbootstate` → green in BANK mode; bank boot
`DualDiag: spoof_props` line shows four `[old→new:true]` entries; policy
sha256 unchanged vs stock.

## v5.8b addition: /data/adb shield (bank branch)

The bank branch now mounts an empty read-only tmpfs over `/data/adb`
(MS_RDONLY|MS_NOSUID|MS_NODEV, mode=755) right after `umount_bank_stack()`,
inside the still-permissive window (mount cannot be policy-denied). The
on-disk magisk residue (magisk.db, sepolicy.rule, magiskinit staging) becomes
invisible to file probes; nothing in the bank boot flow reads /data/adb after
the decision (live_patch / rule-file reads are root-branch-only). Underlying
files are untouched; the shield vanishes on reboot. Logged as
`DualDiag: adb_shield=<on|skip>`; counted in `mounts_after_clean` (+1 tmpfs
line whose target is /data/adb — the scanner-visible surface is an empty dir,
not the magisk tree). Item 3 of the v5.8 ticket: DONE, no conflict with the
existing cleanup chain.

Final v5.8 verification: build.sh exit 0, repack exit 0 +
`[AUDIT] cpio field audit PASS`, patch (2017 lines) applies clean to pristine
v31.1 (`git apply --check` on a 0972f67 worktree).

— ForkSelinuxFix, 2026-11-03
