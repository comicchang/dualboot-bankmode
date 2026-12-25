#!/usr/bin/env bash
# Build the BankMode companion switcher APK (com.ooxxcc.bankmode).
# Toolchain: javac + AOSP prebuilts (android.jar, zipalign, d8)
# + Android build-tools (aapt2, apksigner).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
REPO="$(dirname "$ROOT")"
if [ -f "$REPO/.envs/config/build.env" ]; then
  # shellcheck disable=SC1091
  source "$REPO/.envs/config/build.env"
fi
if [ -f "$ROOT/.envs/config/build.env" ]; then
  # shellcheck disable=SC1091
  source "$ROOT/.envs/config/build.env"
fi

AOSP="${AOSP_PREBUILTS:?Set AOSP_PREBUILTS in environment or .envs/config/build.env}"
BT="${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS in environment or .envs/config/build.env}"
OUT="$ROOT/out"

ANDROID_JAR="$(ls "$AOSP"/sdk/*/public/android.jar | sort -V | tail -1)"
ZIPALIGN="$AOSP/build-tools/linux-x86/bin/zipalign"
AOSP_D8="$AOSP/cmdline-tools/tools/bin/d8"

echo "== android.jar: $ANDROID_JAR"
command -v javac >/dev/null || { echo "javac missing"; exit 1; }
for t in "$BT/aapt2" "$BT/apksigner" "$ZIPALIGN"; do
  [ -x "$t" ] || { echo "tool missing/not executable: $t"; exit 1; }
done
[ -f "$AOSP_D8" ] || { echo "aosp d8 missing: $AOSP_D8"; exit 1; }

mkdir -p "$OUT/classes" "$OUT/dex"
find "$OUT/classes" -type f -delete

if [ -d "$ROOT/assets" ]; then
  AAPT2_ASSETS="-A $ROOT/assets"
else
  AAPT2_ASSETS=""
fi

echo "== javac"
find "$ROOT/src" -name '*.java' > "$OUT/sources.txt"
javac --release 11 -classpath "$ANDROID_JAR" -d "$OUT/classes" @"$OUT/sources.txt"
jar cf "$OUT/classes.jar" -C "$OUT/classes" .

echo "== d8"
sh "$AOSP_D8" --min-api 26 --output "$OUT/dex" "$OUT/classes.jar"

echo "== aapt2 compile+link"
"$BT/aapt2" compile --dir "$ROOT/res" -o "$ROOT/out/res.zip"
# shellcheck disable=SC2086
"$BT/aapt2" link -I "$ANDROID_JAR" --manifest "$ROOT/AndroidManifest.xml" -R "$ROOT/out/res.zip" $AAPT2_ASSETS -o "$OUT/base.apk"

echo "== inject classes.dex"
python3 "$ROOT/inject_dex.py" "$OUT/base.apk" "$OUT/dex/classes.dex"

echo "== zipalign"
"$ZIPALIGN" -f 4 "$OUT/base.apk" "$OUT/aligned.apk"

echo "== sign"
if [ ! -f "$OUT/keystore.jks" ]; then
  if [ "${ALLOW_NEW_KEYSTORE:-0}" != "1" ]; then
    echo "ERROR: $OUT/keystore.jks missing. Refusing to silently generate a new key."
    echo "Restore keystore.jks from backup, or run: ALLOW_NEW_KEYSTORE=1 ./build.sh"
    exit 1
  fi
  echo "!! ALLOW_NEW_KEYSTORE=1: generating new keystore"
  keytool -genkeypair -keystore "$OUT/keystore.jks" -storepass android -keypass android \
    -alias bankmode -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=BankMode, O=Local, C=CN"
fi
"$BT/apksigner" sign --ks "$OUT/keystore.jks" --ks-key-alias bankmode \
  --ks-pass pass:android --key-pass pass:android \
  --out "$OUT/BankMode.apk" "$OUT/aligned.apk"

"$BT/apksigner" verify "$OUT/BankMode.apk" && rm -f "$OUT/base.apk" "$OUT/aligned.apk" "$OUT/res.zip" "$OUT"/*.idsig && echo "OK: $OUT/BankMode.apk"
