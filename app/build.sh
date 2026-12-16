#!/bin/bash
# Baut die BlockBridge-APK ohne Gradle, nur mit den offiziellen Android-Build-Tools.
#
# Braucht: ANDROID_SDK_ROOT (mit build-tools und platforms/android-36), ANDROID_NDK_HOME,
# Go >= 1.26 im PATH, Java (javac), python3, zip.
# Signieren: SCHLUESSEL=/pfad/zu/schluessel.jks, Passwort in derselben Datei mit Endung .pass,
# Alias in SCHLUESSEL_ALIAS (Standard: ps5bruecke). Ohne SCHLUESSEL wird ein Testschlüssel
# erzeugt – so gebaute APKs lassen sich NICHT über die offizielle Version installieren.
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Bitte ANDROID_SDK_ROOT setzen}}
BT=$SDK/build-tools/${BUILD_TOOLS:-36.1.0}
PLATTFORM=$SDK/platforms/android-36/android.jar
KERN=${KERN:-../kern}
VERSION_CODE=19
VERSION_NAME=1.10
MIN_SDK=26
TARGET_SDK=36

rm -rf build/apk && mkdir -p build/apk/gen build/apk/classes build/apk/dex
# Kern (Go) bauen, wenn nicht vorhanden oder KERN_NEU=1
if [ ! -f build/nativ/lib/arm64-v8a/libblockbridge.so ] || [ "${KERN_NEU:-0}" = "1" ]; then
    "$KERN/bau-kern.sh" "$PWD/build/nativ/lib"
fi
# Lizenztexte aller im Kern enthaltenen Bibliotheken für „Info → Lizenzen“
mkdir -p assets
python3 "$KERN/werkzeuge/lizenzen.py" build/nativ/lib/arm64-v8a/libblockbridge.so assets/lizenzen.txt
"$BT/aapt2" compile --dir res -o build/apk/res.zip
"$BT/aapt2" link -o build/apk/base.apk -I "$PLATTFORM" --manifest AndroidManifest.xml -A assets \
    --java build/apk/gen --min-sdk-version $MIN_SDK --target-sdk-version $TARGET_SDK \
    --version-code $VERSION_CODE --version-name $VERSION_NAME build/apk/res.zip
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$PLATTFORM:$BT/core-lambda-stubs.jar" -Xlint:all -Xlint:-options \
    -d build/apk/classes $(find src build/apk/gen -name '*.java') 2>&1 | grep -v '^Picked up' || true
test -f build/apk/classes/de/ps5bruecke/MainActivity.class
"$BT/d8" --release --min-api $MIN_SDK --lib "$PLATTFORM" --output build/apk/dex \
    $(find build/apk/classes -name '*.class') 2>&1 | grep -v '^Picked up' || true
test -f build/apk/dex/classes.dex
cp build/apk/base.apk build/apk/unsigned.apk
(cd build/apk/dex && zip -q -X ../unsigned.apk classes.dex)
(cd build/nativ && zip -q -X -r ../apk/unsigned.apk lib)
"$BT/zipalign" -f -p 4 build/apk/unsigned.apk build/apk/aligned.apk

if [ -z "${SCHLUESSEL:-}" ]; then
    SCHLUESSEL=build/test-schluessel.jks
    if [ ! -f "$SCHLUESSEL" ]; then
        echo "Hinweis: Kein SCHLUESSEL gesetzt – erzeuge einen Testschlüssel."
        printf 'android' > build/test-schluessel.pass
        keytool -genkeypair -keystore "$SCHLUESSEL" -storepass android -keypass android -alias ps5bruecke \
            -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=BlockBridge Test" >/dev/null 2>&1
    fi
fi
"$BT/apksigner" sign --ks "$SCHLUESSEL" --ks-pass file:"${SCHLUESSEL%.jks}.pass" \
    --ks-key-alias "${SCHLUESSEL_ALIAS:-ps5bruecke}" \
    --out build/BlockBridge-$VERSION_NAME.apk build/apk/aligned.apk 2>&1 | grep -v '^Picked up' || true
rm -f build/BlockBridge-$VERSION_NAME.apk.idsig
ls -la build/BlockBridge-$VERSION_NAME.apk
