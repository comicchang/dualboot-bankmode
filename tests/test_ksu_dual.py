import importlib.util
import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
SRC_C = ROOT / "boot-switcher/ksu-dual/ksu_dual_init.c"
BUILD_SH = ROOT / "boot-switcher/ksu-dual/build_ksu_dual.sh"
HOST_BIN = ROOT / "boot-switcher/ksu-dual/out/ksu_dual_init_host"
ARM64_BIN = ROOT / "boot-switcher/ksu-dual/out/ksu_dual_init"
REPACK_PY = ROOT / "boot-switcher/tools/ksu_dual_repack.py"
DUAL_REPACK_PY = ROOT / "boot-switcher/tools/dual_repack.py"


def _load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, str(path))
    mod = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(mod)
    return mod


def _build_synthetic_ko(modinfo_bytes: bytes, undef_names=(), defined_names=()) -> bytes:
    """构造最小合法 ELF64 relocatable 对象（含 .shstrtab/.modinfo/.symtab/.strtab）。"""
    shstrtab = b"\x00.shstrtab\x00.modinfo\x00.symtab\x00.strtab\x00"
    strtab = bytearray(b"\x00")
    syms = bytearray(b"\x00" * 24)  # STN_UNDEF
    for name in undef_names:
        off = len(strtab)
        strtab += name.encode("ascii") + b"\x00"
        # st_name(I), st_info(B), st_other(B), st_shndx(H), st_value(Q), st_size(Q)
        syms += struct.pack("<IBBHQQ", off, 0x10, 0, 0, 0, 0)
    for name in defined_names:
        off = len(strtab)
        strtab += name.encode("ascii") + b"\x00"
        syms += struct.pack("<IBBHQQ", off, 0x12, 0, 2, 0x100, 16)

    ehdr_size = 64
    shstr_off = ehdr_size
    mi_off = (shstr_off + len(shstrtab) + 7) & ~7
    sym_off = (mi_off + len(modinfo_bytes) + 7) & ~7
    str_off = (sym_off + len(syms) + 7) & ~7
    shoff = (str_off + len(strtab) + 7) & ~7

    ehdr = struct.pack(
        "<16sHHIQQQIHHHHHH",
        b"\x7fELF\x02\x01\x01" + b"\x00" * 9,
        1,        # ET_REL
        183,      # EM_AARCH64
        1,        # EV_CURRENT
        0, 0,
        shoff,
        0,
        ehdr_size,
        0, 0,
        64,       # e_shentsize
        5,        # NULL, .shstrtab, .modinfo, .symtab, .strtab
        1,        # e_shstrndx
    )
    sh_null = b"\x00" * 64
    sh_shstr = struct.pack("<IIQQQQIIQQ", 1, 3, 0, 0, shstr_off, len(shstrtab), 0, 0, 1, 0)
    sh_mi = struct.pack("<IIQQQQIIQQ", 11, 1, 2, 0, mi_off, len(modinfo_bytes), 0, 0, 1, 0)
    sh_sym = struct.pack("<IIQQQQIIQQ", 20, 2, 0, 0, sym_off, len(syms), 4, 1, 8, 24)
    sh_str = struct.pack("<IIQQQQIIQQ", 28, 3, 0, 0, str_off, len(strtab), 0, 0, 1, 0)

    blob = bytearray(ehdr)
    blob += shstrtab
    blob += b"\x00" * (mi_off - len(blob))
    blob += modinfo_bytes
    blob += b"\x00" * (sym_off - len(blob))
    blob += syms
    blob += b"\x00" * (str_off - len(blob))
    blob += strtab
    blob += b"\x00" * (shoff - len(blob))
    blob += sh_null + sh_shstr + sh_mi + sh_sym + sh_str
    return bytes(blob)


def _build_synthetic_init_boot(entries, total_size=2 * 1024 * 1024) -> bytes:
    """构造最小合法 boot header v4 + lz4_legacy ramdisk + AVB tail 镜像。"""
    dr = _load_module("dual_repack", DUAL_REPACK_PY)
    with tempfile.TemporaryDirectory() as td:
        td_p = Path(td)
        cpio_p = td_p / "rd.cpio"
        lz4_p = td_p / "rd.lz4"
        cpio_p.write_bytes(dr.cpio_write(entries))
        subprocess.run(["lz4", "-l", "-9", "-f", str(cpio_p), str(lz4_p)],
                       check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        rd = lz4_p.read_bytes()

    page = 4096
    hdr = bytearray(page)
    hdr[0:8] = b"ANDROID!"
    # kernel_size=0, ramdisk_size=len(rd), os_version=(17<<25)|(26<<4)|10, header_size=1584, reserved*4=0, header_ver=4
    osv = (17 << 25) | (26 << 4) | 10
    struct.pack_into("<9I", hdr, 8, 0, len(rd), osv, 1584, 0, 0, 0, 0, 4)

    rd_pad = (len(rd) + page - 1) & ~(page - 1)
    payload = bytes(hdr) + rd + b"\x00" * (rd_pad - len(rd))
    vbmeta = b"AVB0" + b"\x00" * (0x2c0 - 4)
    vb_off = (len(payload) + page - 1) & ~(page - 1)
    footer = dr.build_footer(vb_off, len(vbmeta))

    out = bytearray(payload)
    out += b"\x00" * (vb_off - len(out))
    out += vbmeta
    out += b"\x00" * (total_size - 64 - len(out))
    out += footer
    return bytes(out)


class KsuDualTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        src_mtime = SRC_C.stat().st_mtime
        need_build = (
            not HOST_BIN.is_file()
            or not ARM64_BIN.is_file()
            or HOST_BIN.stat().st_mtime < src_mtime
            or ARM64_BIN.stat().st_mtime < src_mtime
        )
        if need_build:
            subprocess.run([str(BUILD_SH)], check=True)

    def test_parse_ksu_config_trims_comments_and_joins(self):
        with tempfile.TemporaryDirectory() as td:
            cfg = Path(td) / "ksu_config"
            cfg.write_text("# header\n  allow_shell=1 \n\n  norc=0\r\n", encoding="utf-8")
            out = subprocess.check_output([str(HOST_BIN), "--test-parse-cfg", str(cfg)], text=True)
            self.assertEqual(out.strip(), "allow_shell=1 norc=0")

    def test_patch_init_requires_exact_single_match(self):
        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            one = td_p / "one.bin"
            one.write_bytes(b"HEAD\x00/system/bin/init\x00TAIL")
            out_one = td_p / "one.out"
            subprocess.run([str(HOST_BIN), "--test-patch-init", str(one), str(out_one)], check=True)
            self.assertEqual(out_one.read_bytes(), b"HEAD\x00/data/ksudual_s2\x00TAIL")

            zero = td_p / "zero.bin"
            zero.write_bytes(b"HEAD\x00/vendor/bin/init\x00TAIL")
            r0 = subprocess.run([str(HOST_BIN), "--test-patch-init", str(zero), str(td_p / "z.out")],
                                capture_output=True)
            self.assertNotEqual(r0.returncode, 0)

            two = td_p / "two.bin"
            two.write_bytes(b"\x00/system/bin/init\x00mid\x00/system/bin/init\x00")
            r2 = subprocess.run([str(HOST_BIN), "--test-patch-init", str(two), str(td_p / "t.out")],
                                capture_output=True)
            self.assertNotEqual(r2.returncode, 0)

    def test_patch_modinfo_rewrites_longer_vermagic(self):
        orig_mi = b"license=GPL\x00name=kernelsu\x00vermagic=6.18.1-short\x00depends=\x00"
        new_vm = "6.18.21-android17-5-g805aa6adea19-abogki565292102-4k SMP preempt mod_unload modversions aarch64"
        with tempfile.TemporaryDirectory() as td:
            ko_in = Path(td) / "in.ko"
            ko_out = Path(td) / "out.ko"
            ko_in.write_bytes(_build_synthetic_ko(orig_mi))
            subprocess.run([str(HOST_BIN), "--test-patch-modinfo", str(ko_in), str(ko_out), new_vm], check=True)

            patched = ko_out.read_bytes()
            e_shoff = struct.unpack("<Q", patched[40:48])[0]
            mi_sh = struct.unpack("<IIQQQQIIQQ", patched[e_shoff + 128:e_shoff + 192])
            mi_off, mi_sz = mi_sh[4], mi_sh[5]
            mi_blob = patched[mi_off:mi_off + mi_sz]
            entries = [x for x in mi_blob.split(b"\x00") if x]
            self.assertIn(b"license=GPL", entries)
            self.assertIn(b"name=kernelsu", entries)
            self.assertIn(b"depends=", entries)
            self.assertIn(f"vermagic={new_vm}".encode("ascii"), entries)
            self.assertFalse(any(b"6.18.1-short" in x for x in entries))

    def test_patch_kallsyms_resolves_undef_to_shn_abs(self):
        orig_mi = b"license=GPL\x00name=kernelsu\x00vermagic=6.18.1\x00"
        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            ko_in = td_p / "in.ko"
            ko_out = td_p / "out.ko"
            ksym_f = td_p / "kallsyms"
            ko_in.write_bytes(_build_synthetic_ko(
                orig_mi,
                undef_names=["avtab_alloc", "ebitmap_set_bit", "missing_sym"],
                defined_names=["local_fn"],
            ))
            ksym_f.write_text(
                "0000000000000000 T zero_ignored\n"
                "ffffffc080123450 T avtab_alloc\n"
                "ffffffc080abcdef t ebitmap_set_bit\t[selinux]\n"
                "ffffffc081000000 T ksu_lsm_hook\n",
                encoding="utf-8",
            )
            out = subprocess.check_output(
                [str(HOST_BIN), "--test-patch-kallsyms", str(ko_in), str(ko_out), str(ksym_f)],
                text=True,
            ).strip()
            self.assertEqual(out, "PATCH_KALLSYMS_OK total=3 resolved=2 unresolved=1 already=1")

            patched = ko_out.read_bytes()
            e_shoff = struct.unpack("<Q", patched[40:48])[0]
            sym_sh = struct.unpack("<IIQQQQIIQQ", patched[e_shoff + 192:e_shoff + 256])
            sym_off, sym_sz = sym_sh[4], sym_sh[5]
            syms = [
                struct.unpack("<IBBHQQ", patched[sym_off + i:sym_off + i + 24])
                for i in range(0, sym_sz, 24)
            ]
            # syms[1]=avtab_alloc, syms[2]=ebitmap_set_bit, syms[3]=missing_sym, syms[4]=local_fn
            self.assertEqual((syms[1][3], syms[1][4]), (0xFFF1, 0xFFFFFFC080123450))
            self.assertEqual((syms[2][3], syms[2][4]), (0xFFF1, 0xFFFFFFC080ABCDEF))
            self.assertEqual((syms[3][3], syms[3][4]), (0, 0))
            self.assertEqual((syms[4][3], syms[4][4]), (2, 0x100))

    def test_read_proc_handles_zero_st_size_procfs(self):
        proc_file = Path("/proc/sys/kernel/kptr_restrict")
        if not proc_file.is_file():
            self.skipTest("/proc/sys/kernel/kptr_restrict unavailable")
        # 确认真实 procfs 文件 st_size == 0，确保回归覆盖 procfs 场景
        self.assertEqual(proc_file.stat().st_size, 0)
        out = subprocess.check_output([str(HOST_BIN), "--test-read-proc", str(proc_file)], text=True)
        self.assertIn("READ_PROC_OK", out)
        self.assertRegex(out, r"val=[012]")

    def test_consume_bank_once_flag_state_machine(self):
        with tempfile.TemporaryDirectory() as td:
            meta = Path(td)
            flag = meta / "ksudual_bank_once"

            # 1. ENOENT -> BANK_FLAG_ABSENT (0)
            out0 = subprocess.check_output([str(HOST_BIN), "--test-consume-flag", str(flag), str(meta)], text=True)
            self.assertEqual(out0.strip(), "CONSUME_RC=0")

            # 2. 普通文件 -> 消费并删除 -> BANK_FLAG_CONSUMED (1)；二次调用返回 0
            flag.write_text("1\n", encoding="utf-8")
            out1 = subprocess.check_output([str(HOST_BIN), "--test-consume-flag", str(flag), str(meta)], text=True)
            self.assertEqual(out1.strip(), "CONSUME_RC=1")
            self.assertFalse(flag.exists())
            out2 = subprocess.check_output([str(HOST_BIN), "--test-consume-flag", str(flag), str(meta)], text=True)
            self.assertEqual(out2.strip(), "CONSUME_RC=0")

            # 3. 符号链接/目录 -> 拒绝消费 (-1)
            target = meta / "real_target"
            target.write_text("x", encoding="utf-8")
            flag.symlink_to(target)
            out_sym = subprocess.check_output([str(HOST_BIN), "--test-consume-flag", str(flag), str(meta)], text=True)
            self.assertEqual(out_sym.strip(), "CONSUME_RC=-1")
            self.assertTrue(flag.is_symlink())
            flag.unlink()

            # 4. 只读目录无法 unlink -> 返回错误 (-1) 拒绝锁死在银行态（仅非 root 用户生效）
            if os.geteuid() != 0:
                ro_dir = meta / "ro_meta"
                ro_dir.mkdir()
                ro_flag = ro_dir / "ksudual_bank_once"
                ro_flag.write_text("1\n", encoding="utf-8")
                os.chmod(ro_dir, 0o555)
                try:
                    out_ro = subprocess.check_output(
                        [str(HOST_BIN), "--test-consume-flag", str(ro_flag), str(ro_dir)],
                        text=True,
                    )
                    self.assertEqual(out_ro.strip(), "CONSUME_RC=-1")
                    self.assertTrue(ro_flag.exists())
                finally:
                    os.chmod(ro_dir, 0o755)

    def test_repack_elf_guard_accepts_arm64_static_and_rejects_bad(self):
        repack = _load_module("ksu_dual_repack", REPACK_PY)
        repack.verify_aarch64_static_elf(ARM64_BIN.read_bytes(), str(ARM64_BIN))
        with self.assertRaises(SystemExit):
            repack.verify_aarch64_static_elf(b"not an elf", "bad")
        with self.assertRaises(SystemExit):
            repack.verify_aarch64_static_elf(HOST_BIN.read_bytes(), str(HOST_BIN))

    def test_repack_end_to_end_stock_and_ksu_bases_with_differing_metadata(self):
        dr = _load_module("dual_repack", DUAL_REPACK_PY)
        repack = _load_module("ksu_dual_repack", REPACK_PY)
        stock_init_stub = b"ELF_STOCK\x00/system/bin/init\x00END"
        ko_stub = b"FAKE_KO_DATA"

        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            ko_file = td_p / "kernelsu.ko"
            ko_file.write_bytes(ko_stub)

            # A) stock base（init mode=0o100750, mtime=12345，与目标 0o100755/0 不同！）
            stock_entries = [
                dr.Entry("dev", 0o040755, 0, 0, 2, 0, b"", ino=1),
                dr.Entry("dev/console", 0o020600, 0, 0, 1, 0, b"", rmaj=5, rmin=1, ino=2),
                dr.Entry("init", 0o100750, 0, 0, 1, 12345, stock_init_stub, ino=3),
            ]
            stock_img = td_p / "stock.img"
            stock_img.write_bytes(_build_synthetic_init_boot(stock_entries))
            out_stock = td_p / "out_stock" / "dual.img"
            repack.repack_image(stock_img, ARM64_BIN, out_stock, ko_file, "allow_shell=1")
            self.assertTrue(out_stock.is_file())
            # 确认无临时目录或暂存文件残留
            self.assertEqual([p.name for p in out_stock.parent.iterdir()], ["dual.img"])

            # B) ksu-lkm base（init mode=0o100750, mtime=9999，覆盖替换场景 + --kernelsu-ko 覆盖）
            ko_override = td_p / "kernelsu_v2.ko"
            ko_override.write_bytes(b"UPDATED_KO_PAYLOAD")
            ksu_entries = [
                dr.Entry("dev", 0o040755, 0, 0, 2, 0, b"", ino=1),
                dr.Entry("init", 0o100750, 0, 0, 1, 9999, b"OLD_KSUINIT", ino=2),
                dr.Entry("init.real", 0o100750, 0, 0, 1, 0, stock_init_stub, ino=3),
                dr.Entry("kernelsu.ko", 0o100755, 0, 0, 1, 0, ko_stub, ino=4),
                dr.Entry("ksu_config", 0o100644, 0, 0, 1, 0, b"allow_shell=1", ino=5),
            ]
            ksu_img = td_p / "ksu.img"
            ksu_img.write_bytes(_build_synthetic_init_boot(ksu_entries))
            out_ksu = td_p / "out_ksu" / "dual.img"
            repack.repack_image(ksu_img, ARM64_BIN, out_ksu, ko_override)
            self.assertTrue(out_ksu.is_file())
            self.assertEqual([p.name for p in out_ksu.parent.iterdir()], ["dual.img"])

            # C) 审计负路径：篡改 AVB footer 必须被 audit_repacked_image 拒绝
            bad_img = td_p / "bad_avb.img"
            raw_ok = bytearray(out_ksu.read_bytes())
            raw_ok[-64:-60] = b"BAD!"
            bad_img.write_bytes(bytes(raw_ok))
            rd_sz = struct.unpack("<I", raw_ok[12:16])[0]
            with self.assertRaises(SystemExit):
                repack.audit_repacked_image(
                    ksu_entries, bad_img, td_p, 4096, rd_sz,
                    {"init": (0o100755, 0, 0, 1, 0, ARM64_BIN.read_bytes())},
                    0x4e000, 0x2c0,
                )

            # D) 审计负路径：保留条目元数据漂移必须被 audit_repacked_image 拒绝
            drifted_base = [
                dr.Entry("dev", 0o040700, 0, 0, 2, 0, b"", ino=1),  # mode 与输出 0o040755 不同
                dr.Entry("init", 0o100750, 0, 0, 1, 9999, b"OLD_KSUINIT", ino=2),
                dr.Entry("init.real", 0o100750, 0, 0, 1, 0, stock_init_stub, ino=3),
                dr.Entry("kernelsu.ko", 0o100755, 0, 0, 1, 0, ko_stub, ino=4),
                dr.Entry("ksu_config", 0o100644, 0, 0, 1, 0, b"allow_shell=1", ino=5),
            ]
            ok_bytes = out_ksu.read_bytes()
            _, _, _, _, ok_vb_off, ok_vb_sz = struct.unpack(">4sIIQQQ", ok_bytes[-64:-28])
            with self.assertRaises(SystemExit):
                repack.audit_repacked_image(
                    drifted_base, out_ksu, td_p, 4096, rd_sz,
                    {
                        "init": (0o100755, 0, 0, 1, 0, ARM64_BIN.read_bytes()),
                        "kernelsu.ko": (0o100755, 0, 0, 1, 0, ko_override.read_bytes()),
                    },
                    ok_vb_off, ok_vb_sz,
                )

    def test_java_boot_mode_tracker_state_machine(self):
        candidates = []
        if os.environ.get("ANDROID_JAR"):
            candidates.append(Path(os.environ["ANDROID_JAR"]))
        if os.environ.get("ANDROID_HOME"):
            candidates.extend(sorted((Path(os.environ["ANDROID_HOME"]) / "platforms").glob("android-*/android.jar"), reverse=True))
        candidates.extend(sorted((Path.home() / "android-sdk/platforms").glob("android-*/android.jar"), reverse=True))
        candidates.append(ROOT.parents[2] / "aosp/prebuilts/sdk/latest/public/android.jar")
        android_jar = next((p for p in candidates if p.is_file()), None)
        if android_jar is None:
            self.skipTest("android.jar not available on host")
        tracker_java = ROOT / "app/src/com/ooxxcc/bankmode/BootModeTracker.java"
        driver_src = r"""
import com.ooxxcc.bankmode.BootModeTracker;
import com.ooxxcc.bankmode.BootModeTracker.EvalResult;
import com.ooxxcc.bankmode.BootModeTracker.Mode;

public class Driver {
    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }
    public static void main(String[] args) {
        check(BootModeTracker.isLegacyDualState("bank"), "bank legacy");
        check(BootModeTracker.isLegacyDualState("root"), "root legacy");
        check(!BootModeTracker.isLegacyDualState(null), "null not legacy");
        check(!BootModeTracker.isLegacyDualState("garbage"), "garbage not legacy");

        // 1a. 同一次启动 boot-1 内刚排队进银行态，立刻 refreshStatus(WORK_ROOT, boot-1) -> 必须保留 pending=boot-1
        EvalResult r1a = BootModeTracker.evaluate(true, true, null, "boot-1", "boot-1", null);
        check(r1a.mode == Mode.WORK_ROOT && "boot-1".equals(r1a.nextPendingFromBootId) && r1a.nextConfirmedBankBootId == null, "r1a same-boot pending preserved");

        // 1b. 跨重启回到 boot-2 工作态 -> 清除陈旧 pending 与 confirmed
        EvalResult r1b = BootModeTracker.evaluate(true, true, null, "boot-2", "boot-1", "boot-1");
        check(r1b.mode == Mode.WORK_ROOT && r1b.nextPendingFromBootId == null && r1b.nextConfirmedBankBootId == null, "r1b cross-boot cleared");

        // 2. 从 r1a 保留的 pending=boot-1 重启到 boot-2 无 Root（即便存在陈旧 suPresent=true 残留！）-> 必须优先确认为 BANK_KSU_ONCE
        EvalResult r2 = BootModeTracker.evaluate(false, true, null, "boot-2", r1a.nextPendingFromBootId, r1a.nextConfirmedBankBootId);
        check(r2.mode == Mode.BANK_KSU_ONCE && r2.nextPendingFromBootId == null && "boot-2".equals(r2.nextConfirmedBankBootId), "r2 bank overrides stale su");

        // 3. 同一次启动 boot-2 内重复刷新 -> 持续保持 BANK_KSU_ONCE
        EvalResult r3 = BootModeTracker.evaluate(false, false, null, "boot-2", r2.nextPendingFromBootId, r2.nextConfirmedBankBootId);
        check(r3.mode == Mode.BANK_KSU_ONCE && "boot-2".equals(r3.nextConfirmedBankBootId), "r3");

        // 4. 银行态再次重启到 boot-3 仍无 Root（工作态加载失败！）-> 绝不伪装为银行态
        EvalResult r4 = BootModeTracker.evaluate(false, false, null, "boot-3", r3.nextPendingFromBootId, r3.nextConfirmedBankBootId);
        check(r4.mode == Mode.UNEXPECTED_UNROOTED, "r4");

        // 5. 未经本应用触发的无 Root 普通机/首启失败 -> UNEXPECTED_UNROOTED
        EvalResult r5 = BootModeTracker.evaluate(false, false, null, "boot-9", null, null);
        check(r5.mode == Mode.UNEXPECTED_UNROOTED, "r5");

        // 6. 旧 DualInit 银行态
        EvalResult r6 = BootModeTracker.evaluate(false, false, "bank", "boot-4", null, null);
        check(r6.mode == Mode.BANK_LEGACY_DUAL, "r6");

        // 7. 同一次启动 boot-5 存在 su 但未授权且非银行态 -> WORK_SU_UNAUTH
        EvalResult r7 = BootModeTracker.evaluate(false, true, null, "boot-5", "boot-5", null);
        check(r7.mode == Mode.WORK_SU_UNAUTH, "r7");

        System.out.println("BOOT_MODE_TRACKER_OK");
    }
}
"""
        with tempfile.TemporaryDirectory() as td:
            td_p = Path(td)
            (td_p / "Driver.java").write_text(driver_src, encoding="utf-8")
            subprocess.run(
                ["javac", "-cp", str(android_jar), "-d", str(td_p), str(tracker_java), str(td_p / "Driver.java")],
                check=True,
            )
            out = subprocess.check_output(["java", "-cp", str(td_p), "Driver"], text=True).strip()
            self.assertEqual(out, "BOOT_MODE_TRACKER_OK")


if __name__ == "__main__":
    unittest.main()
