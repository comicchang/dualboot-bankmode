#!/usr/bin/env python3
"""Forensic comparison of init_boot images: header v4, ramdisk, cpio newc, AVB footer."""
import struct, subprocess, sys, hashlib, os

IMGS = {
    "dual":   "out/init_boot_a_dual_FINAL.img",
    "stock":  "img/stock_init_boot.img",
    "magisk": "img/init_boot_a_magisk.img",
}

def parse_header(b):
    magic = b[0:8]
    assert magic == b"ANDROID!", f"bad magic {magic!r}"
    f = {}
    # v3/v4 layout: kernel_size@8 ramdisk_size@12 os_version@16 header_size@20
    # reserved[4]@24 header_version@40 cmdline[1536]@44, v4 signature_size@1580
    f["kernel_size"], f["ramdisk_size"], f["os_version"], f["header_size"] = \
        struct.unpack_from("<4I", b, 8)
    f["reserved4"] = struct.unpack_from("<4I", b, 24)
    f["header_version"] = struct.unpack_from("<I", b, 40)[0]
    f["cmdline"] = b[44:44+1536].split(b"\0")[0].decode()
    # v4 signature_size @1580
    if len(b) >= 1584:
        f["boot_signature_size"] = struct.unpack_from("<I", b, 1580)[0]
    return f

def decode_os_version(v):
    a = (v >> 25) & 0x7F; b_ = (v >> 18) & 0x7F; c = (v >> 11) & 0x7F
    return f"{a}.{b_}.{c}"

def decode_os_patch(v):
    y = (v >> 4) & 0x7F; m = v & 0xF
    return f"{2000+y}-{m:02d}"

def parse_avb_footer(img):
    b = img[-64:]
    magic = b[0:4]
    if magic != b"AVBf":
        return {"magic": magic, "ERROR": "no AVBf at EOF-64"}
    (ver_major, ver_minor, orig_size, vbmeta_off, vbmeta_size, rsv) = struct.unpack_from(">IIQQQ28s", b, 4)
    return {"magic": "AVBf", "version": f"{ver_major}.{ver_minor}", "original_image_size": orig_size,
            "vbmeta_offset": vbmeta_off, "vbmeta_size": vbmeta_size}

def cpio_entries(cpio_bytes):
    """Parse newc cpio; return list of dicts with all header fields + name + data offset."""
    entries = []
    off = 0
    n = len(cpio_bytes)
    while off + 110 <= n:
        if cpio_bytes[off:off+6] != b"070701":
            # maybe padding zeros
            if cpio_bytes[off] == 0:
                break
            raise ValueError(f"bad magic at {off}: {cpio_bytes[off:off+6]!r}")
        hexf = lambda i: int(cpio_bytes[off+6+i*8 : off+6+(i+1)*8], 16)
        (ino, mode, uid, gid, nlink, mtime, fsize, dmaj, dmin, rmaj, rmin,
         namesize, chksum) = [hexf(i) for i in range(13)]
        name = cpio_bytes[off+110 : off+110+namesize-1].decode("utf-8", "replace")
        data_off = off + 110 + namesize
        data_off = (data_off + 3) & ~3
        data = cpio_bytes[data_off : data_off+fsize]
        entries.append(dict(ino=ino, mode=mode, uid=uid, gid=gid, nlink=nlink, mtime=mtime,
                            size=fsize, dev=f"{dmaj}:{dmin}", rdev=f"{rmaj}:{rmin}",
                            name=name, chk=chksum, data=data,
                            hdr_off=off, data_off=data_off))
        nxt = data_off + fsize
        off = (nxt + 3) & ~3
        if name == "TRAILER!!!":
            break
    return entries

def modestr(mode):
    t = mode & 0o170000
    k = {0o140000:"sock",0o120000:"link",0o100000:"file",0o060000:"blk",0o040000:"dir",0o020000:"chr",0o010000:"fifo"}.get(t, f"?{oct(t)}")
    return f"{k} {oct(mode & 0o7777)}"

def sha(b): return hashlib.sha256(b).hexdigest()[:16]

def main():
    result = {}
    for tag, path in IMGS.items():
        img = open(path, "rb").read()
        h = parse_header(img)
        hdr_end = 4096  # page size for v4
        rdblob_off = hdr_end
        rdblob = img[rdblob_off : rdblob_off + h["ramdisk_size"]]
        footer = parse_avb_footer(img)
        print(f"===== {tag}: {path}")
        print(f"  file size          : {len(img)} (0x{len(img):x})")
        print(f"  header_version     : {h['header_version']}  header_size={h['header_size']}")
        print(f"  kernel_size        : {h['kernel_size']}")
        print(f"  ramdisk_size       : {h['ramdisk_size']} (0x{h['ramdisk_size']:x})")
        print(f"  os_version         : raw=0x{h['os_version']:08x} -> os {decode_os_version(h['os_version'])} patch {decode_os_patch(h['os_version'])}")
        print(f"  cmdline            : {h['cmdline']!r}")
        print(f"  reserved           : {' '.join(f'{x:08x}' for x in h['reserved4'])}")
        print(f"  boot_signature_size: {h.get('boot_signature_size')}")
        print(f"  ramdisk lz4 magic  : {rdblob[0:4].hex()} ({'lz4-legacy' if rdblob[0:4]==bytes([2,0x21,0x4c,0x18]) else 'lz4-new' if rdblob[0:4]==bytes([4,0x22,0x4d,0x18]) else 'OTHER'})")
        print(f"  ramdisk sha256[:16]: {sha(rdblob)}")
        print(f"  AVB footer         : {footer}")
        if footer.get("magic") == "AVBf":
            vo = footer["vbmeta_offset"]
            vm = img[vo:vo+4]
            print(f"  vbmeta magic @0x{vo:x}: {vm}  (AVB0={'OK' if vm==b'AVB0' else 'BAD'})")
        # decompress ramdisk
        with open(f"rd_{tag}.lz4", "wb") as f: f.write(rdblob)
        p = subprocess.run(["lz4", "-d", "-f", f"rd_{tag}.lz4", f"rd_{tag}.cpio"], capture_output=True, text=True)
        if p.returncode != 0:
            print(f"  LZ4 DECOMPRESS FAILED: {p.stderr}")
            continue
        cpio = open(f"rd_{tag}.cpio", "rb").read()
        print(f"  decompressed cpio  : {len(cpio)} bytes  sha256[:16]={sha(cpio)}")
        ents = cpio_entries(cpio)
        print(f"  cpio entries       : {len(ents)} (incl TRAILER)")
        with open(f"entries_{tag}.txt", "w") as f:
            for i, e in enumerate(ents):
                f.write(f"{i:03d} off=0x{e['hdr_off']:06x} ino={e['ino']:#x} {modestr(e['mode']).split()[1]:>5} {modestr(e['mode']).split()[0]:<5} uid={e['uid']} gid={e['gid']} nlink={e['nlink']} size={e['size']:<9} rdev={e['rdev']:<7} {e['name']}  [data_sha={sha(e['data']) if e['size']<10_000_000 else 'big'}]\n")
        result[tag] = (h, footer, ents)

    print("\n===== header field diffs")
    base = result["stock"][0]
    for tag in ("magisk", "dual"):
        h = result[tag][0]
        diffs = {k: (base[k], h[k]) for k in ("header_version","kernel_size","ramdisk_size","os_version","os_patch_level","boot_signature_size") if base.get(k) != h.get(k)}
        print(f"  {tag} vs stock: {diffs if diffs else 'identical (in compared fields)'}")

    print("\n===== tail 128 bytes hexdump (each image)")
    for tag, path in IMGS.items():
        img = open(path, "rb").read()
        print(f"-- {tag} (len {len(img)})")
        tail = img[-128:]
        for i in range(0, 128, 16):
            row = tail[i:i+16]
            print(f"   {len(img)-128+i:08x}  {row.hex(' ')}  {''.join(chr(c) if 32<=c<127 else '.' for c in row)}")


if __name__ == "__main__":
    main()
