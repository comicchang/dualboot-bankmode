#!/usr/bin/env bash
# repack.sh — build the dual-mode (bank/root) init_boot image.
#
# Usage:
#   ./repack.sh <base.img> <magiskinit> <init-ld> <out.img> [reference-magisk.img]
#
# Pipeline (documented in docs/DESIGN.md §7):
#   unpack_bootimg.py   (AOSP, tools/mkbootimg)      -> header params + ramdisk blob
#   lz4 -d              (ramdisk is lz4-legacy)     -> ramdisk.cpio
#   dual_repack.py      (cpio edit + rebuild)       -> new ramdisk.lz4 (lz4 -l)
#   mkbootimg.py        (AOSP, boot header v4)      -> raw payload
#   vbmeta+AVB footer   (stale descriptors, rewritten offsets)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO="$(dirname "$ROOT")"
for envf in "$REPO/.envs/config/build.env" "$REPO/.envs/config/repack.env" "$ROOT/.envs/config/repack.env"; do
  if [ -f "$envf" ]; then
    # shellcheck disable=SC1090
    source "$envf"
  fi
done

BASE="${1:?usage: repack.sh <base.img> <magiskinit> <init-ld> <out.img> [reference-magisk.img]}"
INIT="${2:?missing magiskinit}"
INITLD="${3:?missing init-ld}"
OUTIMG="${4:?missing output path}"
REFMAGISK="${5:-${REFMAGISK:?Set REFMAGISK in .envs/config/repack.env or pass as 5th argument}}"

echo "== unpack header"
python3 "$ROOT/tools/mkbootimg/unpack_bootimg.py" --boot_img "$BASE" --out "$ROOT/out/unpack-base" 2>&1 | sed 's/^/   /'

echo "== ramdisk cpio rebuild + boot image assembly"
python3 "$ROOT/tools/dual_repack.py" \
    --base "$BASE" \
    --magiskinit "$INIT" \
    --init-ld "$INITLD" \
    --reference-magisk-img "$REFMAGISK" \
    --out "$OUTIMG"

echo "== verify output header"
python3 "$ROOT/tools/mkbootimg/unpack_bootimg.py" --boot_img "$OUTIMG" --out "$ROOT/out/unpack-out" 2>&1 | sed 's/^/   /'

echo "== hashes"
sha256sum "$BASE" "$OUTIMG"
cmp -s <(lz4 -d -f "$ROOT/out/unpack-base/ramdisk" - 2>/dev/null | sha256sum) \
       <(lz4 -d -f "$ROOT/out/unpack-out/ramdisk" - 2>/dev/null | sha256sum) \
    && echo "WARNING: ramdisk unchanged" || echo "ramdisk: changed (expected)"
echo "== done: $OUTIMG"
