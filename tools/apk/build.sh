#!/usr/bin/env bash
# v18: builds the Pocket Docs Android app on a GitHub runner (called by .github/workflows/apk.yml).
# The same way as Label Check: Capacitor 8, "remote URL": the app opens https://harisonbd.github.io/docs/, so new website
# versions arrive by themselves. This script makes a fresh Android project each time (nothing Android-specific is kept in
# the repo), adds "Open with" / "Share to" Pocket Docs (manifest.py), our MainActivity (save to Downloads, files from
# other apps), the icon, the version, signs the APK with the key from the secrets, and puts it on the Releases page
# (Obtainium reads it from there).
set -euo pipefail
ROOT="$(pwd)"; HERE="$ROOT/tools/apk"; RUN="${RUN:-0}"; VER="1.0.$RUN"
if [ -z "${APK_KEYSTORE_B64:-}" ] || [ -z "${APK_KEYSTORE_PASS:-}" ]; then
  MSG="The secrets APK_KEYSTORE_B64 and APK_KEYSTORE_PASS are missing (repo Settings -> Secrets and variables -> Actions)."
  if [ "${GITHUB_EVENT_NAME:-}" = "push" ]; then
    echo "::warning::$MSG No app was built. Add the secrets, then press Run workflow."; exit 0
  fi
  echo "::error::$MSG"; exit 1
fi

echo "== tools"
N22="$(ls -d /opt/hostedtoolcache/node/2[2-9].*/x64 2>/dev/null | sort -V | tail -1 || true)"   # Capacitor 8 needs Node 22+
if [ -n "$N22" ]; then export PATH="$N22/bin:$PATH"; fi
export JAVA_HOME="${JAVA_HOME_21_X64:-${JAVA_HOME:-}}"                                           # and JDK 21
export PATH="$JAVA_HOME/bin:$PATH"
node -v; java -version 2>&1 | head -1; echo "ANDROID_HOME=$ANDROID_HOME"

echo "== Capacitor project"
W="${RUNNER_TEMP:-/tmp}/pd-apk"; rm -rf "$W"; mkdir -p "$W/www"; cd "$W"
cp "$HERE/package.json" "$HERE/capacitor.config.json" .
cp "$HERE/www/index.html" www/index.html
npm install --no-audit --no-fund
npx cap add android
APPDIR="$W/android/app"; RES="$APPDIR/src/main/res"; MAN="$APPDIR/src/main/AndroidManifest.xml"

echo "== Open with / Share to Pocket Docs"
python3 -I "$HERE/manifest.py" "$MAN"
grep -q 'android.intent.action.SEND_MULTIPLE' "$MAN" || { echo "::error::Could not add Open with / Share"; cat "$MAN"; exit 1; }

echo "== MainActivity (PDNative: save to Downloads, files from other apps, Back key)"
MA="$(find "$APPDIR/src/main/java" -name MainActivity.java | head -1)"
[ -n "$MA" ] || { echo "::error::MainActivity.java not found"; find "$APPDIR/src/main" -maxdepth 6 | head -50; exit 1; }
cp "$HERE/MainActivity.java" "$MA"
mkdir -p "$RES/xml"; cp "$HERE/file_paths.xml" "$RES/xml/file_paths.xml"
grep -q 'androidx.core.content.FileProvider' "$MAN" || { echo "::error::The FileProvider is not in the manifest"; cat "$MAN"; exit 1; }

echo "== version $VER ($RUN)"
sed -i -E "s/versionCode [0-9]+/versionCode $RUN/; s/versionName \"[^\"]*\"/versionName \"$VER\"/" "$APPDIR/build.gradle"
grep -E 'versionCode|versionName' "$APPDIR/build.gradle"

echo "== icon and start screen (from logo-maskable.png; Pillow in a small venv, no ImageMagick needed)"
if python3 -m venv "$W/venv" && "$W/venv/bin/pip" install --quiet pillow && "$W/venv/bin/python" -I "$HERE/icons.py" "$ROOT/logo-maskable.png" "$RES"; then
  echo "icon ok"
else
  echo "::warning::The icon step failed: the default Capacitor icon stays"
fi

echo "== build"
cd "$W/android"; chmod +x gradlew
./gradlew --no-daemon --stacktrace assembleRelease
UNS="$(find app/build/outputs/apk/release -name '*.apk' | head -1)"
[ -n "$UNS" ] || { echo "::error::No APK was built"; exit 1; }

echo "== sign"
BT="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
umask 077; printf '%s' "$APK_KEYSTORE_B64" | base64 -d > "$W/key.p12"
"$BT/zipalign" -f -p 4 "$UNS" "$W/aligned.apk"
# The key name (alias) is needed only when the key file holds more than one key: secret APK_KEY_ALIAS (optional).
ALIAS=(); if [ -n "${APK_KEY_ALIAS:-}" ]; then ALIAS=(--ks-key-alias "$APK_KEY_ALIAS"); fi
"$BT/apksigner" sign --ks "$W/key.p12" --ks-type PKCS12 "${ALIAS[@]}" \
  --ks-pass env:APK_KEYSTORE_PASS --key-pass env:APK_KEYSTORE_PASS --out "$W/pocket-docs.apk" "$W/aligned.apk"
rm -f "$W/key.p12"
"$BT/apksigner" verify --print-certs "$W/pocket-docs.apk" | grep -i 'SHA-256' | head -2
ls -la "$W/pocket-docs.apk"

echo "== publish on the Releases page"
cd "$ROOT"
sha256sum "$W/pocket-docs.apk" | cut -d' ' -f1 > "$W/pocket-docs.apk.sha256"
gh release create "apk-$VER" "$W/pocket-docs.apk" "$W/pocket-docs.apk.sha256" --latest \
  --title "Pocket Docs app $VER" \
  --notes "Android app for Pocket Docs. It opens https://harisonbd.github.io/docs/ (new versions of the website arrive by themselves). Install the APK, or let Obtainium keep it up to date: add https://github.com/harisonbd/docs in Obtainium. Signing certificate SHA-256: see the build log."
echo "done: apk-$VER"
