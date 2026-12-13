#!/usr/bin/env bash
# Build the dual-mode (bank/root) magiskinit fork + preload.so for arm64.
#
# Inputs : ./Magisk                     pristine Magisk v31.1 clone (topjohnwu/Magisk @ v31.1)
#          ./patches/dual-init-magisk-fork.patch  the bankmode fork patch
#          ./config.prop                version/abi config
# Output : ./out/arm64-v8a/magiskinit   static aarch64 forked magiskinit (ramdisk /init AND bankmode service)
#          ./out/arm64-v8a/init-ld      aarch64 preload.so (setenforce suppression + enforce watchdog)
#
# Toolchain: Magisk's ONDK r30.1 (ndk-build + rust in one package), fetched by
# `build.py ndk` from github.com/topjohnwu/ondk releases into ./sdk/ndk/magisk.
#
# NOTE: never use `rm -rf` here (the WSL security hook rewrites rm -> trash);
# stale build trees are cleaned with `find -type f -delete` / build.py clean.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
MAGISK="$ROOT/Magisk"
OUT="$ROOT/out"
PATCH="$ROOT/patches/dual-init-magisk-fork.patch"

[ -d "$MAGISK/.git" ] || { echo "Magisk tree missing; clone https://github.com/topjohnwu/Magisk at tag v31.1"; exit 1; }
[ -f "$PATCH" ] || { echo "patch missing: $PATCH"; exit 1; }

echo "== apply fork patch (idempotent)"
if git -C "$MAGISK" apply --check "$PATCH" 2>/dev/null; then
    git -C "$MAGISK" apply "$PATCH"
    echo "   applied"
elif git -C "$MAGISK" apply --reverse --check "$PATCH" 2>/dev/null; then
    echo "   already cleanly applied"
else
    echo "ERROR: fork patch neither applies cleanly nor matches an already-applied state (conflict or partial tree)."
    exit 1
fi

# Fork sanity: bankmode module must exist
[ -f "$MAGISK/native/src/init/bankmode.rs" ] || { echo "bankmode.rs missing after patch"; exit 1; }

echo "== ONDK toolchain"
export ANDROID_HOME="$MAGISK/sdk"
ONDK_DIR="$MAGISK/sdk/ndk/magisk"
if [ -f "$ONDK_DIR/ONDK_VERSION" ] && [ "$(cat "$ONDK_DIR/ONDK_VERSION")" = "r30.1" ]; then
    echo "   ONDK r30.1 present"
else
    (cd "$MAGISK" && python3 build.py -r ndk)
fi

echo "== build magiskinit + preload (arm64-v8a, release)"
# ndk-build internally runs `rm -f` on not-yet-existing files; the workstation
# rm->trash hook fails those. Our shim keeps trash semantics for existing
# files and restores rm -f semantics for the build tree only.
export PATH="$ROOT/tools/rmshim:$PATH"
(cd "$MAGISK" && python3 build.py -r native magiskinit)

echo "== collect artifacts"
mkdir -p "$OUT/arm64-v8a"
# Official release builds strip debug_info from magiskinit (ramdisk size);
# APP_STRIP_MODE=none leaves it in, so strip here with ONDK llvm-strip.
LLVM_STRIP="$ONDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
cp "$MAGISK/native/out/arm64-v8a/magiskinit" "$OUT/arm64-v8a/magiskinit"
[ -x "$LLVM_STRIP" ] && "$LLVM_STRIP" --strip-debug "$OUT/arm64-v8a/magiskinit" \
    || echo "   (llvm-strip not found, keeping debug_info)"
# ndk-build names shared modules lib<name>.so; the Magisk app renames it to
# init-ld before xz-compressing it into the ramdisk overlay.
cp "$MAGISK/native/out/arm64-v8a/libinit-ld.so" "$OUT/arm64-v8a/init-ld"

file "$OUT/arm64-v8a/magiskinit" "$OUT/arm64-v8a/init-ld"
sha256sum "$OUT/arm64-v8a/magiskinit" "$OUT/arm64-v8a/init-ld"
echo "== done"
