#!/usr/bin/env bash
# Two APKs for test/t11_update.py: "old" (code 1) and "new" (code 2), both looking for updates on this laptop (10.0.2.2:8099). Never ship them.
set -euo pipefail
cd "$(dirname "$0")/.."; mkdir -p test/out/upd; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
for v in 1 2; do (
  mkdir "$T/$v"; cp -r app build.sh signing.keystore "$T/$v"; ln -s "$PWD/tools" "$T/$v/tools"; cd "$T/$v"
  sed -i 's#https://raw.githubusercontent.com/ukachyuthan/go2-phone-app/main/#http://10.0.2.2:8099/#' app/src/com/go2phone/MainActivity.java
  sed -i "s/versionCode=\"[0-9]*\" android:versionName=\"[^\"]*\"/versionCode=\"$v\" android:versionName=\"test$v\"/; s/<application /<application android:usesCleartextTraffic=\"true\" /" app/AndroidManifest.xml
  ./build.sh > log 2>&1 || { cat log; exit 1; } ) & done; wait
cp "$T/1/Go2Remote.apk" test/out/old.apk; cp "$T/2/Go2Remote.apk" "$T/2/update.txt" test/out/upd/
