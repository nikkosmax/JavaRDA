#!/bin/sh
# Builds javarda.jar (UCI engine). With "apk" also builds the Android app (Linux, see README).
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir -p out/classes
javac --release 8 -d out/classes src/javarda/*.java
mkdir -p out/classes/openings && cp openings/*.tsv out/classes/openings/
cp net/nn.bin out/classes/nn.bin
jar cfe out/javarda.jar javarda.Uci -C out/classes .
[ "$1" = "apk" ] || exit 0

ANDROID_JAR="${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-23/android.jar}"
mkdir -p out/app
javac -nowarn --release 8 -cp "$ANDROID_JAR:out/classes" -d out/app android/src/javarda/app/*.java
cp -r out/classes/javarda/. out/app/javarda/
rm out/app/javarda/Uci*.class
rm -f out/app/javarda/DataGen*.class
dalvik-exchange --dex --output=out/classes.dex out/app
mkdir -p android/assets/openings && cp openings/*.tsv openings/LICENSE-CC0.txt android/assets/openings/
cp net/nn.bin android/assets/nn.bin
aapt package -f -A android/assets -M android/AndroidManifest.xml -I "$ANDROID_JAR" -F out/unaligned.apk
(cd out && aapt add unaligned.apk classes.dex >/dev/null)
zipalign -f -p 4 out/unaligned.apk out/aligned.apk
# The signing key stays outside the source tree. Point JAVARDA_KEYSTORE at yours; an APK signed with a
# different key cannot be installed over an earlier version.
KEYSTORE="${JAVARDA_KEYSTORE:-$HOME/.javarda/debug.keystore}"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
        -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=JavaRDA Debug"
fi
apksigner sign --ks "$KEYSTORE" --ks-pass "pass:${JAVARDA_KEYSTORE_PASS:-android}" --out out/JavaRDA-0.7.6.apk out/aligned.apk
apksigner verify out/JavaRDA-0.7.6.apk
