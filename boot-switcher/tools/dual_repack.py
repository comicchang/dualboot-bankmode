#!/usr/bin/env python3
"""
dual_repack.py — build the dual-mode (bank/root) init_boot image.

Two input modes, auto-detected from the ramdisk cpio content:

  stock input   (no .backup entries):
      * init            -> .backup/init.xz        (xz -9, like Magisk app patch flow)
      * new fork binary -> init                    (static magiskinit fork)
      * add .backup/.magisk   (config, SHA1 = sha1(stock image))
      * add .backup/.rmlist   (NUL-separated overlay paths)
      * add overlay.d/sbin/magisk.xz   (official v31.1 magisk daemon, from the
                                        reference magisk image)
      * add overlay.d/sbin/init-ld.xz  (forked preload.so, xz)

  magisk input  (has .backup entries; used for the host-side dry run):
      * replace init                       with the fork binary
      * replace overlay.d/sbin/init-ld.xz  with xz(forked preload.so)
      * keep magisk.xz / .backup config as-is

Then rebuilds the boot image v4 (empty kernel + new ramdisk, lz4 legacy),
places the original vbmeta blob + rewritten AVB footer at the 4K-aligned end
of the payload (same scheme as the existing Magisk-patched image: stale hash
descriptors, tolerated by the unlocked bootloader), zero-pads to the original
file size.

Usage:
  dual_repack.py --base <init_boot_a_magisk.img> \
                 --magiskinit <built magiskinit> [--init-ld <built init-ld>] \
                 [--reference-magisk-img <img for magisk.xz extraction>] \
                 --out <output image>
"""
import argparse
import hashlib
import lzma
import shutil
import struct
import subprocess
import sys
from pathlib import Path

PAGE = 4096
NEWC_MAGIC = b"070701"
RMLIST = b"overlay.d\x00overlay.d/sbin\x00overlay.d/sbin/init-ld.xz\x00overlay.d/sbin/magisk.xz\x00"


def die(msg: str):
    print(f"! {msg}", file=sys.stderr)
    sys.exit(1)


# ---------------------------------------------------------------- cpio newc

class Entry:
    def __init__(self, name, mode, uid, gid, nlink, mtime, data, ino=0,
                 devmaj=0, devmin=0, rmaj=0, rmin=0):
        self.name = name
        self.mode = mode
        self.uid = uid
        self.gid = gid
        self.nlink = nlink
        self.mtime = mtime
        self.data = data
        self.ino = ino
        # newc header device fields; rdevmajor/rdevminor carry the device
        # number of char/block nodes (dev/null=1:3, console=5:1, ...) and MUST
        # survive the round-trip - zeroing them silently breaks /dev.
        self.devmaj = devmaj
        self.devmin = devmin
        self.rmaj = rmaj
        self.rmin = rmin


def cpio_parse(blob: bytes):
    entries = []
    off = 0
    ino = 0
    while off < len(blob):
        if blob[off:off + 6] != NEWC_MAGIC:
            die(f"bad cpio magic at {off:#x}")
        f = [int(blob[off + 6 + i * 8:off + 6 + i * 8 + 8], 16) for i in range(13)]
        ino_n, mode, uid, gid, nlink, mtime, fsize = f[:7]
        namesize = f[11]
        name = blob[off + 110:off + 110 + namesize - 1].decode()
        dstart = (off + 110 + namesize + 3) & ~3
        data = blob[dstart:dstart + fsize]
        if name == "TRAILER!!!":
            break
        entries.append(Entry(name, mode, uid, gid, nlink, mtime, data, ino_n,
                             devmaj=f[7], devmin=f[8], rmaj=f[9], rmin=f[10]))
        off = (dstart + fsize + 3) & ~3
        ino = max(ino, ino_n)
    return entries, ino


def cpio_write(entries) -> bytes:
    out = bytearray()
    for e in entries:
        name = e.name.encode()
        hdr = NEWC_MAGIC + b"".join(
            b"%08X" % v
            for v in (e.ino, e.mode, e.uid, e.gid, e.nlink, e.mtime, len(e.data),
                      e.devmaj, e.devmin, e.rmaj, e.rmin, len(name) + 1, 0)
        )
        out += hdr + name + b"\x00"
        while len(out) % 4:
            out += b"\x00"
        out += e.data
        while len(out) % 4:
            out += b"\x00"
    # TRAILER in the Magisk-app byte shape: sequential ino, mode 0755, nlink 1
    # (matches the booting reference image; the old all-zero trailer was a
    # cosmetic divergence only, but parity is free here).
    trailer = b"TRAILER!!!\x00"
    hdr = NEWC_MAGIC + b"".join(
        b"%08X" % v
        for v in (max((e.ino for e in entries), default=0) + 1, 0o755, 0, 0, 1, 0,
                  0, 0, 0, 0, 0, len(trailer), 0)
    )
    out += hdr + trailer
    while len(out) % 512:
        out += b"\x00"
    return bytes(out)


def entry_names(entries):
    return {e.name for e in entries}


# ---------------------------------------------------------------- boot image

def parse_header_v4(img: bytes):
    """boot v3/v4: 9 u32s after magic; header occupies one 4096-byte page."""
    if img[:8] != b"ANDROID!":
        die("not an Android boot image")
    fields = struct.unpack("<9I", img[8:44])
    ks, rs, osv = fields[0], fields[1], fields[2]
    hv = fields[8]
    if hv != 4:
        die(f"expected boot header v4, got v{hv}")
    if ks != 0:
        die("unexpected non-empty kernel in init_boot image")
    boot_sig_size = struct.unpack("<I", img[1580:1584])[0]
    if boot_sig_size:
        print(f"[WARN] boot signature section ({boot_sig_size} bytes) present; not preserved")
    return 4096, rs, osv  # ramdisk offset = header page


def parse_os_fields(img: bytes):
    """Match unpack_bootimg.py output: os version + patch level."""
    osv = struct.unpack("<I", img[16:20])[0]
    # AOSP: os_version = (version << 14) | (patch), version = (year-2009)<<7|... —
    # reuse unpack_bootimg semantics via its own module instead:
    return osv


def avb_tail(img: bytes):
    footer = img[-64:]
    if footer[:4] != b"AVBf":
        die("input image has no AVB footer")
    _, vmaj, vmin, orig_isz, vb_off, vb_sz = struct.unpack(">4sIIQQQ", footer[:36])
    vbmeta = img[vb_off:vb_off + vb_sz]
    if vbmeta[:4] != b"AVB0":
        die("vbmeta blob not found at footer offset")
    return footer, vbmeta, vb_sz


def build_footer(vbmeta_off: int, vbmeta_size: int) -> bytes:
    return struct.pack(
        ">4sIIQQQ28x",
        b"AVBf", 1, 0, vbmeta_off, vbmeta_off, vbmeta_size,
    )


# ---------------------------------------------------------------- audit

def audit(base_entries, out_img_path: Path, hdr_size: int, expected_rd_size: int,
          expected_added: set, data_ok: set):
    """Re-parse the written image's ramdisk and diff every newc header field
    against the base cpio. Catches silent field drops (the rdev regression was
    exactly that). Whitelist: ino (renumbered), data of entries the tool
    intentionally replaced/added, and the TRAILER (rewritten)."""
    out = out_img_path.read_bytes()
    rd_size = struct.unpack("<I", out[12:16])[0]
    assert rd_size == expected_rd_size, f"header ramdisk_size {rd_size} != built {expected_rd_size}"
    blob = out[hdr_size:hdr_size + rd_size]
    lz = out_img_path.parent / "repack-tmp" / "audit.lz4"
    lz.write_bytes(blob)
    subprocess.run(["lz4", "-d", "-f", str(lz), str(lz.with_suffix(".cpio"))],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    out_entries, _ = cpio_parse(lz.with_suffix(".cpio").read_bytes())
    base = {e.name: e for e in base_entries}
    fields = [("mode", "mode"), ("uid", "uid"), ("gid", "gid"), ("nlink", "nlink"),
              ("mtime", "mtime"), ("devmaj", "devmaj"), ("devmin", "devmin"),
              ("rmaj", "rmaj"), ("rmin", "rmin")]
    problems = []
    out_names = {e.name for e in out_entries}
    for e in out_entries:
        if e.name == "TRAILER!!!":
            continue
        b = base.get(e.name)
        if b is None:
            if e.name not in expected_added:
                problems.append(f"{e.name}: unexpected new entry")
            continue
        for of, nf in fields:
            if getattr(b, of) != getattr(e, nf):
                problems.append(f"{e.name}: {of} {getattr(b, of):#o} -> {getattr(e, nf):#o}")
        if b.data != e.data and e.name not in data_ok:
            problems.append(f"{e.name}: data changed unintentionally")
    for n in expected_added:
        if n not in out_names:
            problems.append(f"{n}: expected but missing")
    if problems:
        for p in problems:
            print(f"[AUDIT] FAIL {p}")
        die(f"cpio field audit failed ({len(problems)} problems)")
    print("[AUDIT] cpio field audit PASS: all preserved entries match the base "
          "on mode/uid/gid/nlink/mtime/dev/rdev (ino renumbered by design, "
          "'init' replaced, overlay/.backup entries added)")


# ---------------------------------------------------------------- main

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True, help="input init_boot image (stock, or existing magisk image for dry-run)")
    ap.add_argument("--magiskinit", required=True, help="built forked magiskinit (aarch64)")
    ap.add_argument("--init-ld", help="built forked preload.so; default: keep the one already in the input image")
    ap.add_argument("--reference-magisk-img", help="image providing overlay.d/sbin/magisk.xz when input is stock")
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    base = Path(args.base).read_bytes()
    orig_size = len(base)
    new_init = Path(args.magiskinit).read_bytes()

    hdr_size, ramdisk_size, _ = parse_header_v4(base)
    footer, vbmeta, vb_sz = avb_tail(base)

    # unpack ramdisk (lz4 legacy via CLI)
    tmp = Path(args.out).parent / "repack-tmp"
    tmp.mkdir(parents=True, exist_ok=True)
    rd = tmp / "ramdisk.lz4"
    rd.write_bytes(base[hdr_size:hdr_size + ramdisk_size])
    subprocess.run(["lz4", "-d", "-f", str(rd), str(tmp / "ramdisk.cpio")], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    entries, max_ino = cpio_parse((tmp / "ramdisk.cpio").read_bytes())
    names = entry_names(entries)

    is_magisk_input = ".backup/.magisk" in names
    print(f"input mode: {'magisk-patched (dry run)' if is_magisk_input else 'stock'}")

    replaced_init = False
    replaced_ld = False
    added_names = set()

    if is_magisk_input:
        for e in entries:
            if e.name == "init":
                e.mode, e.uid, e.gid, e.nlink, e.mtime, e.data = 0o100750, 0, 0, 1, 0, new_init
                replaced_init = True
            elif args.init_ld and e.name == "overlay.d/sbin/init-ld.xz":
                e.data = lzma.compress(Path(args.init_ld).read_bytes(), format=lzma.FORMAT_XZ,
                                       check=lzma.CHECK_CRC32)
                replaced_ld = True
        if not replaced_init:
            die("magisk input but no init entry found")
    else:
        # stock input: replicate Magisk's patch flow
        stock_init = next((e for e in entries if e.name == "init"), None)
        if stock_init is None:
            die("stock input but no init entry found")
        # init -> .backup/init.xz
        entries.append(Entry(".backup", 0o040000, 0, 0, 1, 0, b""))
        entries.append(Entry(".backup/init.xz", 0o100750, 0, 0, 1, 0,
                             lzma.compress(stock_init.data, format=lzma.FORMAT_XZ, check=lzma.CHECK_CRC32)))
        sha1 = hashlib.sha1(base).hexdigest()
        cfg = (f"KEEPVERITY=true\nKEEPFORCEENCRYPT=true\nRECOVERYMODE=false\n"
               f"VENDORBOOT=false\nPREINITDEVICE=metadata\nSHA1={sha1}\n").encode()
        entries.append(Entry(".backup/.magisk", 0o100000, 0, 0, 1, 0, cfg))
        entries.append(Entry(".backup/.rmlist", 0o100000, 0, 0, 1, 0, RMLIST))
        entries.append(Entry("overlay.d", 0o040750, 0, 0, 1, 0, b""))
        entries.append(Entry("overlay.d/sbin", 0o040750, 0, 0, 1, 0, b""))
        added_names.update({".backup", ".backup/init.xz", ".backup/.magisk", ".backup/.rmlist",
                            "overlay.d", "overlay.d/sbin"})
        if args.init_ld:
            entries.append(Entry("overlay.d/sbin/init-ld.xz", 0o100644, 0, 0, 1, 0,
                                 lzma.compress(Path(args.init_ld).read_bytes(), format=lzma.FORMAT_XZ,
                                               check=lzma.CHECK_CRC32)))
            added_names.add("overlay.d/sbin/init-ld.xz")
            replaced_ld = True
        if not args.reference_magisk_img:
            die("stock input requires --reference-magisk-img to provide overlay.d/sbin/magisk.xz")
        ref = Path(args.reference_magisk_img).read_bytes()
        rhdr, rrsize, _ = parse_header_v4(ref)
        rdref = tmp / "ref.lz4"
        rdref.write_bytes(ref[rhdr:rhdr + rrsize])
        subprocess.run(["lz4", "-d", "-f", str(rdref), str(tmp / "ref.cpio")], check=True,
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        ref_entries, _ = cpio_parse((tmp / "ref.cpio").read_bytes())
        magisk_xz = next((e for e in ref_entries if e.name == "overlay.d/sbin/magisk.xz"), None)
        if magisk_xz is None:
            die("reference image has no overlay.d/sbin/magisk.xz")
        entries.append(Entry("overlay.d/sbin/magisk.xz", magisk_xz.mode, 0, 0, 1, 0, magisk_xz.data))
        added_names.add("overlay.d/sbin/magisk.xz")
        # fork binary becomes init (keep stock position in list)
        stock_init.mode, stock_init.uid, stock_init.gid, stock_init.nlink, stock_init.mtime, stock_init.data = \
            0o100750, 0, 0, 1, 0, new_init
        replaced_init = True

    for e in entries:  # renumber inodes
        max_ino += 1
        e.ino = max_ino

    cpio_new = cpio_write(entries)
    (tmp / "ramdisk-new.cpio").write_bytes(cpio_new)
    subprocess.run(["lz4", "-l", "-9", "-f", str(tmp / "ramdisk-new.cpio"),
                    str(tmp / "ramdisk-new.lz4")], check=True,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    new_rd = (tmp / "ramdisk-new.lz4").read_bytes()

    # rebuild boot image v4 via AOSP mkbootimg (保留原 header 的 cmdline，防丢失启动参数)
    osv = parse_os_fields(base)
    orig_cmdline = base[44:44 + 1536].split(b"\x00", 1)[0].decode("ascii", errors="strict")
    v_major, v_minor, v_patch = (osv >> 25) & 0x7F, (osv >> 18) & 0x7F, (osv >> 11) & 0x7F
    p_year, p_month = ((osv >> 4) & 0x7F) + 2000, osv & 0xF
    kernel_stub = tmp / "kernel-empty"
    kernel_stub.write_bytes(b"")
    raw = tmp / "dual-raw.img"
    subprocess.run([
        sys.executable, str(Path(__file__).parent / "mkbootimg" / "mkbootimg.py"),
        "--kernel", str(kernel_stub),
        "--ramdisk", str(tmp / "ramdisk-new.lz4"),
        "--header_version", "4",
        "--os_version", f"{v_major}.{v_minor}.{v_patch}",
        "--os_patch_level", f"{p_year}-{p_month:02d}",
        "--cmdline", orig_cmdline,
        "--output", str(raw),
    ], check=True)
    payload = raw.read_bytes()

    # AVB tail: vbmeta blob at 4K-aligned end of payload; the AVB footer goes
    # at the very end of the image (matches the input image's layout).
    vbmeta_off_new = (len(payload) + PAGE - 1) & ~(PAGE - 1)
    footer_new = build_footer(vbmeta_off_new, vb_sz)
    if orig_size < vbmeta_off_new + vb_sz + 64:
        die(f"output payload does not fit input image size ({orig_size})")
    out = bytearray(payload)
    out += b"\x00" * (vbmeta_off_new - len(payload))
    out += vbmeta
    out += b"\x00" * (orig_size - 64 - len(out))
    out += footer_new
    assert len(out) == orig_size

    # 先写临时文件并完成全量 audit，全部通过后再原子替换目标路径，避免审计失败遗留损坏镜像
    staged = tmp / "dual-staged.img"
    staged.write_bytes(bytes(out))

    # post-build audit: every preserved cpio entry must round-trip all header
    # fields (the v1 image shipped with zeroed rdev on /dev nodes)
    expected_added = added_names
    data_ok = {"init"}
    if is_magisk_input:
        expected_added = set()
        data_ok = {"init", "overlay.d/sbin/init-ld.xz"} if replaced_ld else {"init"}
    audit(cpio_parse((tmp / "ramdisk.cpio").read_bytes())[0],
          staged, hdr_size, len(new_rd), expected_added, data_ok)
    shutil.move(str(staged), str(Path(args.out)))

    print(f"ramdisk: {ramdisk_size} -> {len(new_rd)} bytes (lz4 legacy)")
    print(f"init replaced: {replaced_init}, init-ld replaced: {replaced_ld}")
    print(f"vbmeta@{vbmeta_off_new:#x} (size {vb_sz:#x}), footer rewritten, padded to {len(out)} bytes")
    print(f"out: {args.out}  sha256={hashlib.sha256(bytes(out)).hexdigest()}")


if __name__ == "__main__":
    main()
