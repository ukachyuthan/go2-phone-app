#!/usr/bin/env bash
# The emulator's variant, built in a temporary copy: open Wi-Fi, robot at 10.0.2.2. Never ship this one. Output: test/out/test.apk
set -euo pipefail
cd "$(dirname "$0")/.."; T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
cp -r app build.sh signing.keystore "$T"; ln -s "$PWD/tools" "$T/tools"
sed -i 's/if (!pw.isEmpty()) b.setWpa2Passphrase(pw);//; s/192\.168\.12\.1"/10.0.2.2"/g' "$T/app/src/com/go2phone/MainActivity.java"
(cd "$T" && ./build.sh >/dev/null 2>&1); cp "$T/Go2Remote.apk" test/out/test.apk; ls -la test/out/test.apk
