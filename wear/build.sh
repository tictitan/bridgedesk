#!/usr/bin/env bash
# Builds a signed Aria for Wear OS APK (Galaxy Watch 4+, Pixel Watch, …) with the Android
# command-line tools only — same pipeline as android/build.sh. It also compiles a few shared,
# phone-agnostic classes from ../android/src (Store, SecureKey, GoogleAuth, WsClient, AiClient, LocalLlm, RelayBridge)
# so the watch reuses the phone's pinned-TLS hub client and Keystore-encrypted key storage.
set -euo pipefail

SDK="${ANDROID_SDK:-${ANDROID_HOME:-/opt/android-sdk}}"
BT="$(ls -d "$SDK"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"; BT="${BT%/}"
[ -n "$BT" ] || { echo "No build-tools found under $SDK"; exit 1; }
PLATFORM="$(ls "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -1)"
[ -n "$PLATFORM" ] || { echo "No platform found"; exit 1; }
bt() { for e in "" ".bat" ".exe" ".cmd"; do [ -f "$BT/$1$e" ] && { echo "$BT/$1$e"; return; }; done; echo "$BT/$1"; }
AAPT2="$(bt aapt2)"; D8="$(bt d8)"; ZIPALIGN="$(bt zipalign)"; APKSIGNER="$(bt apksigner)"
HERE="$(cd "$(dirname "$0")" && pwd)"
SHARED="$HERE/../android/src/com/bridgedesk/app"
OUT="$HERE/build"
MIN=30   # Wear OS 3+ (Galaxy Watch 4 and newer)
echo "Using build-tools: $BT"
echo "Using platform:    $PLATFORM"

rm -rf "$OUT"; mkdir -p "$OUT/compiled" "$OUT/gen" "$OUT/classes" "$OUT/apk"

echo "[1/7] compile resources"
"$AAPT2" compile --dir "$HERE/res" -o "$OUT/compiled/res.zip"

echo "[2/7] link resources + manifest"
"$AAPT2" link -o "$OUT/apk/base.apk" -I "$PLATFORM" \
  --manifest "$HERE/AndroidManifest.xml" --java "$OUT/gen" \
  --min-sdk-version $MIN --target-sdk-version 34 \
  --version-code "${BD_VERSION_CODE:-3}" --version-name "${BD_VERSION_NAME:-1.1.0}" \
  "$OUT/compiled/res.zip"

echo "[3/7] javac"
{
  find "$HERE/src" "$OUT/gen" -name '*.java'
  for f in Store SecureKey GoogleAuth WsClient AiClient LocalLlm RelayBridge; do echo "$SHARED/$f.java"; done
} > "$OUT/sources.raw"
if command -v cygpath >/dev/null 2>&1; then
  JAVAC_CP="$(cygpath -w "$PLATFORM")"; JAVAC_OUT="$(cygpath -w "$OUT/classes")"
  cygpath -w -f "$OUT/sources.raw" > "$OUT/sources.txt"
else
  JAVAC_CP="$PLATFORM"; JAVAC_OUT="$OUT/classes"; cp "$OUT/sources.raw" "$OUT/sources.txt"
fi
javac -source 17 -target 17 -encoding UTF-8 -classpath "$JAVAC_CP" -d "$JAVAC_OUT" \
  @"$OUT/sources.txt" 2> "$OUT/javac.log" || { cat "$OUT/javac.log"; exit 1; }

echo "[4/7] d8 -> dex"
( cd "$OUT/classes" && jar cf "$OUT/classes.jar" . )
"$D8" --min-api $MIN --lib "$PLATFORM" --output "$OUT/apk" "$OUT/classes.jar" 2>"$OUT/d8.log" || { cat "$OUT/d8.log"; exit 1; }

echo "[5/7] package dex"
cp "$OUT/apk/base.apk" "$OUT/apk/unaligned.apk"
if command -v zip >/dev/null 2>&1; then
  ( cd "$OUT/apk" && zip -q -j unaligned.apk classes.dex )
else
  PY="$(command -v python || command -v python3)"
  [ -n "$PY" ] || { echo "Need either 'zip' or Python to package the apk"; exit 1; }
  APK="$OUT/apk/unaligned.apk" DEX="$OUT/apk/classes.dex" "$PY" - <<'PY'
import os, zipfile
with zipfile.ZipFile(os.environ["APK"], "a", zipfile.ZIP_DEFLATED) as z:
    z.write(os.environ["DEX"], "classes.dex")
PY
fi

echo "[6/7] zipalign"
"$ZIPALIGN" -f -p 4 "$OUT/apk/unaligned.apk" "$OUT/apk/aligned.apk"

echo "[7/7] sign"
# Same release key as the phone app (CI decodes it from ANDROID_KEYSTORE_B64 into
# android/release.keystore; locally android/release.keystore + android/keystore.pass).
KS="${BD_KEYSTORE:-$HERE/../android/release.keystore}"
PASS="${BD_KS_PASS:-}"
[ -z "$PASS" ] && [ -f "$HERE/../android/keystore.pass" ] && PASS="$(cat "$HERE/../android/keystore.pass")"
if [ ! -f "$KS" ] || [ -z "$PASS" ]; then
  echo "  (no release key — signing with a throwaway debug key; updates won't install over other builds)"
  KS="$HERE/debug.keystore"; PASS=bridgedesk
  [ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass bridgedesk -keypass bridgedesk \
      -alias aria -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Aria Watch, O=Aria" >/dev/null 2>&1
fi
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$PASS" --key-pass "pass:$PASS" \
  --min-sdk-version $MIN --out "$HERE/Aria-Watch.apk" "$OUT/apk/aligned.apk"
"$APKSIGNER" verify "$HERE/Aria-Watch.apk" >/dev/null && echo "signature OK"
echo "APK: $HERE/Aria-Watch.apk"
ls -la "$HERE/Aria-Watch.apk"
