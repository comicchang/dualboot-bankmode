import importlib.util
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parent.parent


def _load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, str(path))
    mod = importlib.util.module_from_spec(spec)
    assert spec and spec.loader
    spec.loader.exec_module(mod)
    return mod


class BootToolsTests(unittest.TestCase):
    def test_analyze_os_version_and_patch_masks(self):
        analyze = _load_module("analyze", ROOT / "boot-switcher/diag/analyze.py")
        # Android 17.2.35 + patch 2026-12: ((17<<25)|(2<<18)|(35<<11)|(26<<4)|12)
        packed = (17 << 25) | (2 << 18) | (35 << 11) | (26 << 4) | 12
        self.assertEqual(analyze.decode_os_version(packed), "17.2.35")
        self.assertEqual(analyze.decode_os_patch(packed), "2026-12")

    def test_cpio_roundtrip_preserves_rdev_and_fields(self):
        repack = _load_module("dual_repack", ROOT / "boot-switcher/tools/dual_repack.py")
        entries = [
            repack.Entry("dev", 0o040755, 0, 0, 2, 0, b"", ino=1),
            repack.Entry("dev/console", 0o020600, 0, 0, 1, 0, b"", devmaj=0, devmin=0, rmaj=5, rmin=1, ino=2),
            repack.Entry("init", 0o100750, 0, 0, 1, 12345, b"ELF_STUB", ino=3),
        ]
        blob = repack.cpio_write(entries)
        parsed, max_ino = repack.cpio_parse(blob)
        self.assertEqual(max_ino, 3)
        self.assertEqual(len(parsed), 3)
        by_name = {e.name: e for e in parsed}
        self.assertEqual((by_name["dev/console"].rmaj, by_name["dev/console"].rmin), (5, 1))
        self.assertEqual(by_name["init"].data, b"ELF_STUB")
        self.assertEqual(by_name["init"].mode, 0o100750)


if __name__ == "__main__":
    unittest.main()
