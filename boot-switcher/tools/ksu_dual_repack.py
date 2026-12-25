#!/usr/bin/env python3
"""
ksu_dual_repack.py — 打包单槽 KernelSU-Next LKM 两阶段分流 init_boot 镜像。

基于现有的 KernelSU-Next LKM init_boot 镜像（包含 init/init.real/kernelsu.ko/ksu_config）
或原厂 stock init_boot + 外部 kernelsu.ko：
  - 保留原厂 init.real（逐字节不变）
  - 将 /init 替换为静态编译的 ksu_dual_init（aarch64）
  - 保留/写入 kernelsu.ko 与 ksu_config（默认 allow_shell=1）
  - 重建 boot header v4（lz4 legacy ramdisk，逐字节保留原厂 header 其余字段与 AVB tail）
  - 打包后全量回读审计 cpio 全部字段（替换/新增条目按显式目标规格校验，保留条目逐字段比对）
  - 仅在审计完全通过后通过同目录 os.replace 原子落盘，临时目录由 try/finally 独占清理
"""
import argparse
import hashlib
import os
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

# 复用经过实机验证的 cpio / boot v4 / AVB 工具函数
sys.path.insert(0, str(Path(__file__).parent))
import dual_repack as dr  # noqa: E402

PAGE = dr.PAGE


def verify_aarch64_static_elf(blob: bytes, path_desc: str):
    if len(blob) < 64 or blob[:4] != b"\x7fELF":
        dr.die(f"{path_desc} is not an ELF binary")
    ei_class = blob[4]
    ei_data = blob[5]
    e_machine = struct.unpack("<H", blob[18:20])[0]
    if ei_class != 2 or ei_data != 1 or e_machine != 183:  # EM_AARCH64 = 183
        dr.die(f"{path_desc} must be ELF64 little-endian aarch64 (got class={ei_class}, machine={e_machine})")
    # 确认无 PT_INTERP（必须静态链接，PID 1 环境无动态链接器）
    e_phoff = struct.unpack("<Q", blob[32:40])[0]
    e_phentsize, e_phnum = struct.unpack("<HH", blob[54:58])
    if e_phoff + e_phentsize * e_phnum > len(blob):
        dr.die(f"{path_desc} has truncated program headers")
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type = struct.unpack("<I", blob[off:off + 4])[0]
        if p_type == 3:  # PT_INTERP
            dr.die(f"{path_desc} has PT_INTERP (must be statically linked)")


def verify_init_real_has_single_system_init(init_real: bytes):
    needle = b"\x00/system/bin/init\x00"
    hits = []
    idx = 0
    while True:
        idx = init_real.find(needle, idx)
        if idx == -1:
            break
        hits.append(idx + 1)
        idx += 1
    if len(hits) != 1:
        dr.die(f"init.real expected exactly 1 '\\0/system/bin/init\\0', found {len(hits)}: {hits}")
    print(f"[CHECK] init.real '/system/bin/init' unique match at offset {hits[0]:#x}")


def audit_repacked_image(
    base_entries,
    staged_path: Path,
    tmp_dir: Path,
    hdr_size: int,
    expected_rd_size: int,
    expected_overrides: dict,
    expected_vb_off: int,
    expected_vb_sz: int,
):
    """
    全量回读审计重打包后的 init_boot 镜像：
    - expected_overrides: {name: (mode, uid, gid, nlink, mtime, data)}，用于有意替换或新增的条目；
    - 其余全部保留条目必须与 base 在 mode/uid/gid/nlink/mtime/devmaj/devmin/rmaj/rmin/data 上逐项一致；
    - 同步核验末尾 64 字节 AVBf footer 与 expected_vb_off 处的 AVB0 vbmeta 头部。
    """
    out = staged_path.read_bytes()
    rd_size = struct.unpack("<I", out[12:16])[0]
    if rd_size != expected_rd_size:
        dr.die(f"header ramdisk_size {rd_size} != built {expected_rd_size}")

    footer = out[-64:]
    if footer[:4] != b"AVBf":
        dr.die("repacked image missing AVBf footer")
    _, _, _, orig_isz, vb_off, vb_sz = struct.unpack(">4sIIQQQ", footer[:36])
    if (orig_isz, vb_off, vb_sz) != (expected_vb_off, expected_vb_off, expected_vb_sz):
        dr.die(
            f"AVB footer mismatch: got {(orig_isz, vb_off, vb_sz)} "
            f"!= expected {(expected_vb_off, expected_vb_off, expected_vb_sz)}"
        )
    if out[vb_off:vb_off + 4] != b"AVB0":
        dr.die(f"missing AVB0 magic at vbmeta offset {vb_off:#x}")

    audit_lz = tmp_dir / "audit.lz4"
    audit_cpio = tmp_dir / "audit.cpio"
    audit_lz.write_bytes(out[hdr_size:hdr_size + rd_size])
    subprocess.run(
        ["lz4", "-d", "-f", str(audit_lz), str(audit_cpio)],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    out_entries, _ = dr.cpio_parse(audit_cpio.read_bytes())

    base_map = {e.name: e for e in base_entries}
    out_map = {e.name: e for e in out_entries}
    problems = []

    # 1. 校验每个有意替换/新增条目精确匹配目标元数据与内容
    for name, (exp_mode, exp_uid, exp_gid, exp_nlink, exp_mtime, exp_data) in expected_overrides.items():
        e = out_map.get(name)
        if e is None:
            problems.append(f"{name}: expected override/new entry missing")
            continue
        if (e.mode, e.uid, e.gid, e.nlink, e.mtime) != (exp_mode, exp_uid, exp_gid, exp_nlink, exp_mtime):
            problems.append(
                f"{name}: metadata {(oct(e.mode), e.uid, e.gid, e.nlink, e.mtime)} "
                f"!= expected {(oct(exp_mode), exp_uid, exp_gid, exp_nlink, exp_mtime)}"
            )
        if e.data != exp_data:
            problems.append(f"{name}: data mismatch ({len(e.data)} vs {len(exp_data)} bytes)")

    # 2. 校验输出中无未声明的新增条目，且所有保留条目逐字段一致
    meta_fields = ("mode", "uid", "gid", "nlink", "mtime", "devmaj", "devmin", "rmaj", "rmin")
    for e in out_entries:
        if e.name in expected_overrides:
            continue
        b = base_map.get(e.name)
        if b is None:
            problems.append(f"{e.name}: unexpected new entry")
            continue
        for f in meta_fields:
            if getattr(b, f) != getattr(e, f):
                problems.append(f"{e.name}: {f} {getattr(b, f):#o} -> {getattr(e, f):#o}")
        if b.data != e.data:
            problems.append(f"{e.name}: preserved entry data changed")

    # 3. 校验无条目意外丢失
    for name in base_map:
        if name not in out_map:
            problems.append(f"{name}: base entry missing from output")

    if problems:
        for p in problems:
            print(f"[AUDIT] FAIL {p}", file=sys.stderr)
        dr.die(f"cpio audit failed ({len(problems)} problems)")

    print(
        "[AUDIT] PASS: all overridden/added entries match target spec and all preserved "
        "entries match base on mode/uid/gid/nlink/mtime/dev/rdev/data"
    )


def repack_image(base_path: Path, dual_init_path: Path, out_path: Path,
                 kernelsu_ko_path: Path | None = None, ksu_config: str = "allow_shell=1") -> str:
    base = base_path.read_bytes()
    orig_size = len(base)
    dual_init_bytes = dual_init_path.read_bytes()
    verify_aarch64_static_elf(dual_init_bytes, str(dual_init_path))

    hdr_size, ramdisk_size, _ = dr.parse_header_v4(base)
    _, vbmeta, vb_sz = dr.avb_tail(base)

    out_path = out_path.resolve()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp = Path(tempfile.mkdtemp(prefix=".ksu-dual-repack-", dir=str(out_path.parent)))
    staged_in_out_dir = None

    try:
        rd = tmp / "ramdisk.lz4"
        rd.write_bytes(base[hdr_size:hdr_size + ramdisk_size])
        subprocess.run(
            ["lz4", "-d", "-f", str(rd), str(tmp / "ramdisk.cpio")],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        raw_cpio = (tmp / "ramdisk.cpio").read_bytes()
        entries, max_ino = dr.cpio_parse(raw_cpio)
        base_entries, _ = dr.cpio_parse(raw_cpio)
        names = dr.entry_names(entries)

        is_ksu_base = ("init.real" in names and "kernelsu.ko" in names)
        print(f"input mode: {'ksu-lkm' if is_ksu_base else 'stock'}")

        expected_overrides = {}

        if is_ksu_base:
            init_entry = next((e for e in entries if e.name == "init"), None)
            init_real_entry = next((e for e in entries if e.name == "init.real"), None)
            if init_entry is None or init_real_entry is None:
                dr.die("ksu-lkm base missing init or init.real")
            verify_init_real_has_single_system_init(init_real_entry.data)
            init_entry.mode = 0o100755
            init_entry.uid = 0
            init_entry.gid = 0
            init_entry.nlink = 1
            init_entry.mtime = 0
            init_entry.data = dual_init_bytes
            expected_overrides["init"] = (0o100755, 0, 0, 1, 0, dual_init_bytes)
            if kernelsu_ko_path is not None:
                ko_bytes = kernelsu_ko_path.read_bytes()
                ko_entry = next(e for e in entries if e.name == "kernelsu.ko")
                ko_entry.mode = 0o100755
                ko_entry.uid = 0
                ko_entry.gid = 0
                ko_entry.nlink = 1
                ko_entry.mtime = 0
                ko_entry.data = ko_bytes
                expected_overrides["kernelsu.ko"] = (0o100755, 0, 0, 1, 0, ko_bytes)
        else:
            if kernelsu_ko_path is None:
                dr.die("stock base requires --kernelsu-ko")
            stock_init = next((e for e in entries if e.name == "init"), None)
            if stock_init is None:
                dr.die("stock base missing init")
            verify_init_real_has_single_system_init(stock_init.data)
            orig_init_mode = stock_init.mode
            orig_init_data = stock_init.data
            ko_bytes = kernelsu_ko_path.read_bytes()
            cfg_bytes = ksu_config.encode("ascii")

            entries.append(dr.Entry("init.real", orig_init_mode, 0, 0, 1, 0, orig_init_data))
            entries.append(dr.Entry("kernelsu.ko", 0o100755, 0, 0, 1, 0, ko_bytes))
            entries.append(dr.Entry("ksu_config", 0o100644, 0, 0, 1, 0, cfg_bytes))
            stock_init.mode = 0o100755
            stock_init.uid = 0
            stock_init.gid = 0
            stock_init.nlink = 1
            stock_init.mtime = 0
            stock_init.data = dual_init_bytes

            expected_overrides["init"] = (0o100755, 0, 0, 1, 0, dual_init_bytes)
            expected_overrides["init.real"] = (orig_init_mode, 0, 0, 1, 0, orig_init_data)
            expected_overrides["kernelsu.ko"] = (0o100755, 0, 0, 1, 0, ko_bytes)
            expected_overrides["ksu_config"] = (0o100644, 0, 0, 1, 0, cfg_bytes)

        for e in entries:
            max_ino += 1
            e.ino = max_ino

        cpio_new = dr.cpio_write(entries)
        (tmp / "ramdisk-new.cpio").write_bytes(cpio_new)
        subprocess.run(
            ["lz4", "-l", "-9", "-f", str(tmp / "ramdisk-new.cpio"), str(tmp / "ramdisk-new.lz4")],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        new_rd = (tmp / "ramdisk-new.lz4").read_bytes()

        # 直接基于原厂 boot header v4 首 4096 字节页更新 ramdisk_size，逐字节保留其余全部字段
        header_page = bytearray(base[:PAGE])
        struct.pack_into("<I", header_page, 12, len(new_rd))
        rd_padded_len = (len(new_rd) + PAGE - 1) & ~(PAGE - 1)
        payload = bytes(header_page) + new_rd + (b"\x00" * (rd_padded_len - len(new_rd)))

        vbmeta_off_new = (len(payload) + PAGE - 1) & ~(PAGE - 1)
        footer_new = dr.build_footer(vbmeta_off_new, vb_sz)
        if orig_size < vbmeta_off_new + vb_sz + 64:
            dr.die(f"output payload does not fit input image size ({orig_size})")
        out = bytearray(payload)
        out += b"\x00" * (vbmeta_off_new - len(payload))
        out += vbmeta
        out += b"\x00" * (orig_size - 64 - len(out))
        out += footer_new
        assert len(out) == orig_size

        # 在目标同目录创建唯一暂存文件，完成全量审计后再 os.replace 原子替换
        fd, staged_name = tempfile.mkstemp(prefix=f".{out_path.name}.", suffix=".staged", dir=str(out_path.parent))
        staged_in_out_dir = Path(staged_name)
        try:
            with os.fdopen(fd, "wb") as f:
                f.write(out)
                f.flush()
                os.fsync(f.fileno())
        except BaseException:
            if staged_in_out_dir.exists():
                staged_in_out_dir.unlink()
            raise

        audit_repacked_image(
            base_entries, staged_in_out_dir, tmp, hdr_size, len(new_rd),
            expected_overrides, vbmeta_off_new, vb_sz,
        )
        os.replace(str(staged_in_out_dir), str(out_path))
        staged_in_out_dir = None

        digest = hashlib.sha256(bytes(out)).hexdigest()
        print(f"ramdisk: {ramdisk_size} -> {len(new_rd)} bytes (lz4 legacy)")
        print(f"vbmeta@{vbmeta_off_new:#x} (size {vb_sz:#x}), footer rewritten, padded to {len(out)} bytes")
        print(f"out: {out_path}  sha256={digest}")
        return digest
    finally:
        if staged_in_out_dir is not None and staged_in_out_dir.exists():
            staged_in_out_dir.unlink()
        shutil.rmtree(tmp, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser(description="Repack KernelSU-Next LKM init_boot with ksu_dual_init")
    ap.add_argument("--base", required=True, help="基础 init_boot 镜像（KernelSU-Next LKM 或原厂 stock）")
    ap.add_argument("--dual-init", required=True, help="静态编译的 arm64 ksu_dual_init 可执行文件")
    ap.add_argument("--kernelsu-ko", help="可选：当 --base 为原厂 stock 镜像时提供 kernelsu.ko")
    ap.add_argument("--ksu-config", default="allow_shell=1", help="ksu_config 内容（默认 allow_shell=1）")
    ap.add_argument("--out", required=True, help="输出 init_boot 镜像路径")
    args = ap.parse_args()

    repack_image(
        Path(args.base),
        Path(args.dual_init),
        Path(args.out),
        Path(args.kernelsu_ko) if args.kernelsu_ko else None,
        args.ksu_config,
    )


if __name__ == "__main__":
    main()
