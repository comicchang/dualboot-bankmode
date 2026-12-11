# ROOTCAUSE — dual-mode init_boot bootloop (lhasa, init_boot_a_dual_FINAL.img)

Scope: host-only forensics. Broken artifact: `out/init_boot_a_dual_FINAL.img`
(sha256 `84e32ef869deb97ba7ac7e34b4616d8260092ed77f19ed4fa7c3509e148b9f35`).
References (ground truth): `../img/stock_init_boot.img` (`70daeab5…`, boots),
`../img/init_boot_a_magisk.img` (`655c7234…`, boots). All comparison artifacts
are under `diag/` (`analyze.py`, `analyze.out`, `entries_{stock,magisk,dual}.txt`,
`rd_*.cpio`, `x_*.bin`, `second.strace`, `sandbox/`).

The flashed image was verified to be exactly the committed toolchain's output:
`out/repack-tmp/ramdisk-new.lz4` (10:58:37 run) is byte-identical to the
ramdisk blob inside FINAL (sha256 `8766db3d5d3553a3…`), and the decompressed
cpio matches `repack-tmp/ramdisk-new.cpio` (`ffff3f5c4d556743…`).

---

## Verdict (ranked)

### #1 — PRIMARY: the fork boots the device into a policy state neither reference image ever occupies: **STOCK policy, ENFORCED, with Magisk hijack residue + injected rc files present**

The root cause is not a corrupt byte in the image. It is the fork's central
mechanism — *suppress init's transition to enforcing by interposing
`security_setenforce`* — which **structurally can never fire** on this device,
so the entire boot proceeds under the unpatched stock policy while the
Magisk-style residue (hijack bind over `/system/bin/init` during
`selinux_setup`, tmp_dir binaries, patched init.rc, rc `exec u:r:magisk:s0`
triggers) is live. Under the **patched** policy (official Magisk flow) every
one of those operations is licensed by rules that Magisk itself injects; under
the **stock** policy they are denied. AOSP `init` has hard `LOG(FATAL)` sites
inside exactly this window (PID 1 death → kernel panic → reboot → bootloop;
matches "never reached adbd").

**Proof that the permissive window never opens** (vendored AOSP init,
`diag/../tools/core/init/selinux.cpp` — matches the device generation):

```c
// selinux.cpp:424-432
void SelinuxSetEnforcement() {
    bool kernel_enforcing = (security_getenforce() == 1);   // NOT interposed by the fork
    bool is_enforcing = IsEnforcing();
    if (kernel_enforcing != is_enforcing) {                 // 1 == 1  ->  guard is FALSE
        if (security_setenforce(is_enforcing)) {            // <-- the interposed no-op
            PLOG(FATAL) << "security_setenforce(...) failed";
        }
    }
}
```

* `IsEnforcing()` on a user build returns `true` unconditionally
  (`selinux.cpp:111-115`, `ALLOW_PERMISSIVE_SELINUX` false).
* The kernel's enforcing flag at first policy load is 1 (AOSP/Linux default;
  Android user builds boot enforcing). [INFERENCE: Xiaomi 6.18 kernel follows
  the AOSP default]
* Therefore `kernel_enforcing == is_enforcing` → **`security_setenforce` is
  never called** → the fork's interposed no-op (`preload.c`) is dead code on
  the happy path → **the stock policy loads and the kernel enforces it
  immediately** at `LoadSelinuxPolicyAndroid()`.
* The preload watchdog cannot rescue anything: its thread is spawned inside the
  `selinux_setup` init process and **dies at init's own `execv` to second
  stage** (`selinux.cpp:812`); the 90 s grace period can never elapse in that
  process.

**Concrete fatal sites reachable in this divergent state:**

1. `selinux.cpp:796-798` — hard FATAL inside `SetupSelinux`:

```c
    if (selinux_android_restorecon("/system/bin/init", 0) == -1) {
        PLOG(FATAL) << "restorecon failed of /system/bin/init failed";
    }
```

   `/system/bin/init` is, at this moment, the hijack bind-mount of magiskinit —
   a file whose backing inode lives on the initramfs rootfs/tmpfs **without
   xattr labeling**. Relabeling it to `u:object_r:init_exec:s0` requires
   `relabelfrom` on the current type + `relabelto` on `init_exec` for the
   `kernel` domain (init is still in kernel context here). Stock AOSP policy
   grants only a narrow slice (`system/sepolicy/private/kernel.te`, fetched to
   `diag/notes_kernel.te`):

```
57: allow kernel rootfs:file relabelfrom;      # "Allow init relabel itself"
58: allow kernel init_exec:file relabelto;
19-22: allow kernel tmpfs:{blk_file,chr_file,lnk_file,dir} relabelfrom;   # NOT tmpfs:file
```

   i.e. **`tmpfs:file relabelfrom` is absent from the stock policy**. Magisk's
   patched policy adds exactly the missing rules
   (`Magisk/native/src/sepolicy/rules.rs:118-119`, comment "For relabelling
   files"):

```rust
allow(["kernel"], all, ["file"], ["relabelto"]);
allow(["kernel"], ["tmpfs"], ["file"], ["relabelfrom"]);
```

   The official Magisk image boots because its `security_load_policy`
   interposition swaps in the patched policy *before* this restorecon; the fork
   deliberately loads the stock policy, so if the hijack inode resolves as
   tmpfs-labeled on this device (vendor ramdisk/ramfs layout dependent), the
   restorecon fails and init dies — bootloop. [INFERENCE: inode is rootfs- vs
   tmpfs-labeled depending on Xiaomi's ramdisk layout; both references are
   consistent with magisk needing the tmpfs rule for this very relabel.]
   AOSP itself documents the sensitivity of this exact operation
   (`selinux.cpp`, microdroid branch comment: *"…to avoid granting init
   `tmpfs:file relabelfrom` capability"*).

2. The injected rc (verified byte-exact output of the fork in emulation,
   `sandbox/t_second/data/.magisk/rootdir/system/etc/init/hw/init.rc`):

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
... (3 more `exec u:r:magisk:s0` triggers, plus the zygote `onrestart exec`)
```

   Under the enforced stock policy: the `magisk` domain does not exist → all
   `exec u:r:magisk:s0` triggers fail; and `start bankmode` execs a binary
   resident on magisk's tmp_dir (tmpfs) — stock `init.te` has no
   `init → tmpfs:file execute`, which is why Magisk's own rules add
   `allow(["init","zygote","shell"], ["tmpfs"], ["file"], all)` ("For tmpfs
   overlay on 2SI", `rules.rs:110`). On AOSP these failures are non-fatal
   (logged service/exec failures); an OEM init that escalates exec failures of
   injected late-fs services would bootloop here. [INFERENCE: HyperOS-specific
   escalation — no primary evidence available host-side]

**Why the failure is early and cyclic:** everything after `SetupSelinux` is
stock-equivalent in the fork flow (hijack self-unmounts in
`second_stage()`, real init execs second stage), so a *late*, non-policy
failure would still reach adbd. It didn't. A `LOG(FATAL)` in the
policy-load/restorecon window kills PID 1 pre-adbd and produces exactly the
observed reboot loop. [INFERENCE on the exact FATAL site; the enforced-stock
divergence itself is proven from source.]

### #2 — PROVEN artifact defect (assessed non-fatal, must be fixed): `dual_repack.py` zeroes cpio `rdevmajor/rdevminor`

The only true byte-level divergence of the flashed ramdisk vs both references:

```
$ grep -E "dev/(null|console|urandom|kmsg)" diag/entries_*.txt
dual  : dev/null    chr rdev=0:0   dev/console chr rdev=0:0   dev/urandom chr rdev=0:0   dev/kmsg chr rdev=0:0
stock : dev/null    chr rdev=1:3   dev/console chr rdev=5:1   dev/urandom chr rdev=1:9   dev/kmsg chr rdev=1:11
magisk: dev/null    chr rdev=1:3   dev/console chr rdev=5:1   dev/urandom chr rdev=1:9   dev/kmsg chr rdev=1:11
```

Cause: `tools/dual_repack.py:92` — `cpio_write()` hardcodes
`(..., filesize, 0, 0, 0, 0, namesize, 0)` i.e. devmajor/devminor/rdevmajor/
rdevminor = 0, and `cpio_parse()` (lines 72-77) never captures them either.

Fatality analysis (every consumer between kernel unpack and the tmpfs /dev
re-mount):

* Kernel `console_on_rootfs()` opening `/dev/console` (char 0:0 = ENXIO) →
  warning only, boot continues.
* magiskinit `setup_klog()` (`Magisk/native/src/init/logging.rs:14-46`) opens
  `/dev/null`, `/dev/kmsg`; on failure it `mknod`s `/null`, `/kmsg` at root and
  uses those — self-healing by design.
* Stock first-stage init mounts **tmpfs over /dev first**
  (`first_stage_init.cpp:351`), *then* re-creates `/dev/{kmsg,random,urandom,
  ptmx,null}` with correct numbers (`:372-383`) — the broken ramdisk nodes are
  hidden and never consumed.
* **Empirical:** sandbox PID-1 run of the fork on the corrupted rootfs
  (`diag/sandbox/`) completed first stage; the exec'd stock init then created a
  fresh `/dev/{console,kmsg,null,urandom}` on its tmpfs (observed in
  `sandbox/t_second/dev`). The defect never bit.

Verdict: real regression vs both references, but **not the bootloop cause**.
Fix anyway (see fix plan) — it is a bank-mode forensic-surface wart and a
latent hazard on any kernel/init that consumes ramdisk dev nodes before
mounting tmpfs over /dev.

### #3 — Everything else verified clean (hypotheses eliminated)

| Hypothesis | Evidence | Result |
|---|---|---|
| Boot header v4 fields | `diag/analyze.out`: v4, header_size 1584, os_version `0x220001a9` (17.128.0 / 2026-09), cmdline "", reserved 0, boot_signature_size 0 — **byte-equal across all three images except ramdisk_size** | clean |
| AVB footer/vbmeta | Footer big-endian `AVBf` v1.0, `original_image_size == vbmeta_offset == round-up(4096+ramdisk)` per image, vbmeta_size 704; **vbmeta blob sha256 byte-identical across all three images** (`70cab64d5a2f285e…`); payload padding verified | clean |
| Ramdisk compression | All three lz4-legacy (`02 21 4c 18`); dual decompresses to a complete valid newc cpio (3511808 B, 38 entries incl. TRAILER) | clean |
| cpio entry set/order | All 29 stock entries present in dual (init replaced in-place with the fork, sha `f7f3e04d…` byte-equal to `out/arm64-v8a/magiskinit`, mode 0750 kept); `.backup`+`overlay.d` appended at tail (kernel unpack is order-insensitive; dirs precede children); duplicate `dev` dir entry inherited from stock (stock boots with it); ino renumbering identical in kind to the Magisk app's own repack (proven benign — magisk image boots); `.backup` dir mode 040000 matches the booting magisk image exactly; TRAILER fields zeroed = cosmetic | clean (except rdev, see #2) |
| `.backup/*` members | `.magisk` and `.rmlist` **byte-identical to the booting magisk image** (`KEEPVERITY/KEEPFORCEENCRYPT/RECOVERYMODE/VENDORBOOT/PREINITDEVICE=metadata`, `SHA1=0e88ebc6…` = sha1 of stock img); `magisk.xz` byte-identical to reference; `init.xz` is a valid CRC32 xz of the stock init (decompressed sha `a3c27faf…` == stock `/init`) | clean |
| Fork `init-ld.xz` | Valid xz → 5032 B fork preload (`189d7083…`); ELF identical in shape to the official one (NEEDED libc/libm/libdl, soname `libinit-ld.so`, BIND_NOW); exports **only** `security_setenforce` — the dangerous "stale official preload blocks on the missing `/dev/ack` FIFO" scenario is excluded (no `security_load_policy`, no ack strings in the binary) | clean |
| Fork binaries crash paths | `qemu-aarch64` dispatch runs clean (argv0 init/magisk/bankmode); ELF shape (ET_EXEC static, entry 0x207b70) matches official (0x207ac0); patch touches no first-stage file (`git diff HEAD --stat`: only `bankmode.rs, init.hpp, init.rs, lib.rs, preload.c, rootdir.cpp, rootdir.rs, selinux.rs`) | clean |
| First-stage runtime | **Emulated PID-1 run** of the fork on the extracted dual ramdisk (`diag/sandbox/run1.sh`): proc/sysfs mounts, tmpfs /data stash, `/init`→`/sdcard` rename, `/storage/self/primary` symlink, **`unxz(.backup/init.xz) → /init` restored the exact stock init (2 795 280 B)**, then exec'd it (hung only because the sandbox has no block devices) | works |
| Second-stage runtime | Emulated PID-1 run with `selinux_setup` (`diag/sandbox/run2.sh`, kernel log captured): "Second Stage Init" → tmp_dir staging → rc injection → **`bankmode` staged from `/proc/self/exe`** → `magisk` extracted from `magisk.xz` → `LD_PRELOAD=/dev/preload.so` set → exec chain reached. Injected rc text verified byte-exact | works |
| Watchdog / poll hang (H6) | `bankmode.rs`: `poll_flag` bounded at 55 s; `decide()` runs as an init oneshot (init never blocks on it); watchdog thread dies at init's `execv`; all failures default to bank+enforce | cannot hang boot |

Residual unknown: the device's exact HyperOS init binary may carry additional
FATAL paths in the selinux_setup window that the vendored AOSP tree does not
show; confirming the precise fatal line requires device-side
`/sys/fs/pstore/console-ramoops` after a controlled repro — out of scope here
(no device ops).

---

## Minimal fix plan (one per cause)

1. **`tools/dual_repack.py` — preserve rdev/dev fields (fixes #2).**
   Add `devmaj, devmin, rmaj, rmin` to `Entry`; capture them in
   `cpio_parse()` (fields 8-11 of the newc header, currently read as `f[7..10]`
   and dropped); write them through in `cpio_write()` line 92 instead of the
   four hardcoded `0`s. Add a post-build audit step to `repack.sh`: re-parse
   the output cpio and diff **all 13 header fields per entry** against the
   base cpio (whitelisting ino/init/added entries) — this would have caught
   the rdev regression immediately.

2. **Make the permissive window actually open without touching policy bytes
   (fixes #1's mechanism).** In `preload.c`, additionally interpose
   `security_getenforce` to return 0:

   ```c
   int security_getenforce(void) { return 0; }
   ```

   Then `SelinuxSetEnforcement()` sees `kernel_enforcing(0) != is_enforcing(1)`
   and *does* call the (no-op) interposed `security_setenforce(1)` → returns 0 →
   no FATAL, and the kernel stays in its pre-policy state (permissive-on-load)
   with the **stock policy bytes untouched** — the window the design intended
   opens for real; `bankmode --decide` then reads the flag and `enforce()`s to 1
   in both branches. Ordering is already correct: the constructor runs at the
   `execve("/init", … "selinux_setup")` performed by magiskinit's `exec_init`,
   i.e. *before* `LoadSelinuxPolicyAndroid()`. The watchdog stays as the
   fail-safe (note: it must also `security_setenforce`-proof nothing — it
   writes `/sys/fs/selinux/enforce` directly, which is kernel state, not the
   interposed symbol, so it keeps working).
   *Preserves the bank guarantee:* policy bytes still never modified in bank
   mode; final state enforced; decision file written only after enforcement.

3. **Harden the residue against enforced-stock fallback (defense in depth for
   #1).** In `inject_bankmode_rc()` (rootdir.rs), keep the `service bankmode`
   block but give the late-fs hook the stock-legal shape Magisk itself uses:
   `exec u:r:init:s0 0 0 -- {tmp}/bankmode --decide` (init domain exists in the
   stock policy; removes the dependence on tmpfs-execute-by-service and the
   nonexistent `magisk` domain), and gate the four `exec u:r:magisk:s0`
   triggers behind the decision (bankmode's own `passthrough` already
   no-ops in bank mode — the seclabel switch to a nonexistent domain is what
   must not be reached under stock policy). This keeps a stock-enforced boot
   fully service-clean even if the window never opens again.

4. **Optional parity cleanups (cosmetic, from #3 table):** write `overlay.d`
   dirs with mode 0750 and a non-zero TRAILER (ino/nlink/mode) to match the
   Magisk-app byte shape exactly.

## What the fixes must preserve (bank-mode policy-clean guarantee)

* `/sys/fs/selinux/policy` byte-identical to a stock boot in bank mode — no
  `security_load_policy` interposition, no policy ever written in bank mode
  (fix #2 adds a *read* path only via `getenforce`; it must NOT write/load).
* Fail direction is always bank + enforced: unreadable/garbage flag → bank;
  crash → watchdog enforces; live-patch failure → stock policy stays loaded.
* `/dev/.bankmode` written only after enforcement; preload constructor keeps
  `unsetenv(LD_PRELOAD)` + `unlink(/dev/preload.so)` hygiene.
* `magisk.xz` remains only staged-and-deleted in bank mode; never started.
* No device-visible change to the stock boot path: kernel cmdline, vbmeta,
  header fields, and all non-`init`/non-`.backup`/non-`overlay.d` cpio entries
  stay byte-identical to the stock base (including the rdev values after fix 1).

— BootloopRootCause, 2026-10-29

---

## Addendum — v2 implementation notes (post-authorization fix round)

Fixes were implemented and verified in `FIXVERIFY.md`
(image `init_boot_a_dual_FINAL_v2.img`, sha256 `91681e42d3bbf912…`). Material
notes relative to the fix plan above:

1. **(a) was necessary but not sufficient as written**: interposing
   `security_getenforce → 0` alone leaves the *kernel* enforcing flag at 1, so
   the restorecon relabel and the live patch stay kernel-denied. The
   constructor now also writes `0` to `/sys/fs/selinux/enforce` before policy
   load (audit-only while SELinux is uninitialized), which is what actually
   opens the window. The watchdog became a `fork()` daemon child — the pthread
   version died at init's `execv()` into second stage, i.e. the 90 s grace was
   unreachable.
2. **(c) was realized as a self-cleaning bank surface instead of a seclabel
   change**: the passthrough triggers must keep `u:r:magisk:s0` (magiskd does
   not self-setcon and `deny init adb_data_file dir search` breaks an
   init-domain daemon). Bank mode now deletes the bankmode binary itself, so
   the triggers fail at ENOENT and the bank tmp_dir carries zero fork
   artifacts.
3. **New fatal bug found and fixed during verification**: `cp_afc
   ("/proc/self/exe", "bankmode")` staged a *symlink* — `/proc/self/exe` is
   always one, resolving to `/system/bin/init` after the hijack unmount, i.e.
   the service would have exec'd the **stock init**. Replaced by a content
   copy (`mmap_data` + `xwrite`). The v1 sandbox missed it because its `/init`
   happened to be the fork itself.

