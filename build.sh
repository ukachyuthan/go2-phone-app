#!/usr/bin/env bash
# Builds Go2Remote.apk without Gradle: aapt2 -> javac -> d8 -> sign. Tools live in ./tools (JDK 17, Android SDK 34).
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME=$PWD/tools/jdk PATH=$PWD/tools/jdk/bin:$PATH
BT=tools/sdk/build-tools/35.0.1 PLAT=tools/sdk/platforms/android-34/android.jar OUT=build
rm -rf $OUT; mkdir -p $OUT/classes $OUT/gen $OUT/dex $OUT/lib
$BT/aapt2 compile --dir app/res -o $OUT/res.zip
$BT/aapt2 link -I $PLAT --manifest app/AndroidManifest.xml --java $OUT/gen -A app/assets --auto-add-overlay -o $OUT/base.apk $OUT/res.zip
# JSch: drop the classes for newer desktop Java and optional logging / agent backends that Android does not have
(cd $OUT/lib && unzip -q ../../app/libs/jsch-*.jar && rm -rf META-INF module-info.class && jar cf ../jsch.jar .)
javac -nowarn -Xlint:-options -source 11 -target 11 -classpath $PLAT:$OUT/jsch.jar -d $OUT/classes $(find app/src $OUT/gen -name '*.java')
$BT/d8 --release --min-api 28 --lib $PLAT --output $OUT/dex $(find $OUT/classes -name '*.class') $OUT/jsch.jar 2>$OUT/d8.log || { cat $OUT/d8.log; exit 1; }
(cd $OUT/dex && jar uf ../base.apk classes*.dex)
$BT/zipalign -f 4 $OUT/base.apk $OUT/aligned.apk
# signing key: made on first build, stays on this laptop. Updates must be signed with the same one.
[ -f signing.keystore ] || keytool -genkeypair -keystore signing.keystore -storepass go2remote -alias app -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Go2 Remote" 2>/dev/null
$BT/apksigner sign --ks signing.keystore --ks-pass pass:go2remote --out Go2Remote.apk $OUT/aligned.apk
$BT/apksigner verify Go2Remote.apk
rm -f Go2Remote.apk.idsig; ls -la Go2Remote.apk
# what the app compares itself with: version code, name, SHA-256. Push it together with the APK.
echo "$(sed -n 's/.*versionCode="\([0-9]*\)" android:versionName="\([^"]*\)".*/\1 \2/p' app/AndroidManifest.xml) $(sha256sum Go2Remote.apk | cut -d' ' -f1)" | tee update.txt
