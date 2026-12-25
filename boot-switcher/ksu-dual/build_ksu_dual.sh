#!/usr/bin/env bash
# 编译单槽 KernelSU-Next 两阶段分流引导器 ksu_dual_init（aarch64 静态可执行文件）
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="$DIR/out"
mkdir -p "$OUT"

CC_ARM64="${CC_ARM64:-aarch64-linux-gnu-gcc}"
STRIP_ARM64="${STRIP_ARM64:-aarch64-linux-gnu-strip}"

echo "== 编译 arm64 静态 ksu_dual_init"
"$CC_ARM64" -static -Os -Wall -Wextra -Werror \
    -fno-stack-protector -ffunction-sections -fdata-sections -Wl,--gc-sections \
    -o "$OUT/ksu_dual_init.unstripped" "$DIR/ksu_dual_init.c"
cp "$OUT/ksu_dual_init.unstripped" "$OUT/ksu_dual_init"
"$STRIP_ARM64" --strip-all "$OUT/ksu_dual_init"
chmod 0755 "$OUT/ksu_dual_init"

file "$OUT/ksu_dual_init"
ls -lh "$OUT/ksu_dual_init"
sha256sum "$OUT/ksu_dual_init"

if command -v gcc >/dev/null 2>&1; then
    echo "== 编译宿主机自测版 ksu_dual_init_host"
    gcc -O2 -Wall -Wextra -Werror -o "$OUT/ksu_dual_init_host" "$DIR/ksu_dual_init.c"
fi
