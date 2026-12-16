#!/bin/bash
# Release bauen
#
# Gibt es für die Version in app/build.sh noch kein GitHub-Release, prüft und testet dieses Skript
# den Kern (go vet, Beispiel-Konsole), baut die signierte APK, prüft den Signaturschlüssel und
# veröffentlicht das Release v<Version>. Der Text kommt aus dem Abschnitt „## <Version>“ in
# CHANGELOG.md. Die Apps finden das Release dann über ihre Update-Suche.
#
# Läuft in GitHub Actions (.github/workflows/release.yml) bei jedem Push auf main. Eine neue Version
# entsteht also einfach so: VERSION_CODE/VERSION_NAME in app/build.sh und `const version` in
# kern/main.go erhöhen, Abschnitt in CHANGELOG.md schreiben, hochladen.
#
# Umgebung:
#   SCHLUESSEL_B64, SCHLUESSEL_PASS  Signaturschlüssel (GitHub-Secrets BLOCKBRIDGE_SCHLUESSEL/_PASSWORT)
#   SCHLUESSEL                       oder: Pfad zur .jks (Passwort in .pass daneben), z. B. für Tests
#   GH_TOKEN                         für das Release (in GitHub Actions: github.token)
#   TROCKEN=1                        alles bauen und prüfen, aber nichts veröffentlichen
#   GO                               Go-Befehl (Standard: go)
set -euo pipefail
cd "$(dirname "$0")/../.."
WURZEL=$PWD
GO=${GO:-go}
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
TROCKEN=${TROCKEN:-0}

fehler() {
    echo "::error::$1"
    exit 1
}

NAME=$(grep -oP '^VERSION_NAME=\K\S+' app/build.sh)
CODE=$(grep -oP '^VERSION_CODE=\K[0-9]+' app/build.sh)
echo "Version in app/build.sh: $NAME (versionCode $CODE)"

# ---------------------------------------------------------------- 1. Schon veröffentlicht?
if gh release view "v$NAME" > /dev/null 2>&1 || gh release view "V$NAME" > /dev/null 2>&1; then
    echo "Das Release $NAME gibt es schon – nichts zu tun."
    exit 0
fi

# ---------------------------------------------------------------- 2. Passt alles zusammen?
KERN_VERSION=$(grep -oP '^const version = "\K[^"]+' kern/main.go)
[ "$KERN_VERSION" = "$NAME" ] || fehler "Version passt nicht: app/build.sh $NAME, kern/main.go $KERN_VERSION"

# Updates gehen nur mit höherem versionCode als die zuletzt veröffentlichte Version.
LETZTES=$(gh release view --json tagName --jq .tagName 2> /dev/null || true)
if [ -n "$LETZTES" ] && git rev-parse -q --verify "refs/tags/$LETZTES" > /dev/null; then
    ALT_CODE=$(git show "$LETZTES:app/build.sh" | grep -oP '^VERSION_CODE=\K[0-9]+')
    echo "Zuletzt veröffentlicht: $LETZTES (versionCode $ALT_CODE)"
    [ "$CODE" -gt "$ALT_CODE" ] || fehler "versionCode $CODE ist nicht höher als bei $LETZTES ($ALT_CODE) – die Apps würden das Update ablehnen."
fi

python3 - "$NAME" > "$TMP/notizen.md" << 'EOF'
import sys
name = sys.argv[1]
zeilen = open('CHANGELOG.md', encoding='utf-8').read().splitlines()
try:
    start = zeilen.index(f'## {name}') + 1
except ValueError:
    sys.exit(f'Kein Abschnitt „## {name}“ in CHANGELOG.md')
abschnitt = []
for z in zeilen[start:]:
    if z.startswith('## '):
        break
    abschnitt.append(z)
text = '\n'.join(abschnitt).strip()
if not text:
    sys.exit(f'Abschnitt „## {name}“ in CHANGELOG.md ist leer')
# Die App zeigt im Update-Dialog die ersten 700 Zeichen.
print(f'Neu in {name}:\n{text}\n\n'
      'KEIN OFFIZIELLES MINECRAFT-PRODUKT. NICHT VON MOJANG ODER MICROSOFT GENEHMIGT ODER MIT IHNEN VERBUNDEN.')
EOF
echo "--- Text des Releases:"
cat "$TMP/notizen.md"
echo "---"

# ---------------------------------------------------------------- 3. Prüfen und testen
cd kern
echo "== go vet"
GOFLAGS=-mod=vendor "$GO" vet ./...
echo "== Kern und Testkonsole bauen"
GOFLAGS=-mod=vendor "$GO" build -o "$TMP/kern" .
GOFLAGS=-mod=vendor "$GO" build -o "$TMP/testkonsole" ./testkonsole
cd "$WURZEL"

echo "== Beispiel-Konsole tritt bei und wird weitergeschickt"
# Der Kern endet, wenn seine Eingabe schließt – darum über „sleep“ offen halten.
setsid bash -c 'sleep 120 | exec "$0" -relais 0 -port 17551 127.0.0.1:19132=Releasetest' "$TMP/kern" \
    > "$TMP/kern.log" 2>&1 &
GRUPPE=$!
sleep 3
OK=1
timeout 60 "$TMP/testkonsole" -ziel 127.0.0.1:17551 -welt Releasetest -ps5 > "$TMP/konsole.log" 2>&1 || OK=0
kill -- -"$GRUPPE" 2> /dev/null || true
wait "$GRUPPE" 2> /dev/null || true
cat "$TMP/konsole.log"
if [ $OK != 1 ] || ! grep -q "KONSOLE OK" "$TMP/konsole.log"; then
    echo "--- Kern:"
    cat "$TMP/kern.log"
    fehler "Beispiel-Konsole wurde nicht weitergeschickt."
fi

# ---------------------------------------------------------------- 4. APK bauen und Signatur prüfen
if [ -n "${SCHLUESSEL_B64:-}" ] && [ -n "${SCHLUESSEL_PASS:-}" ]; then
    (
        umask 077
        printf '%s' "$SCHLUESSEL_B64" | base64 -d > "$TMP/blockbridge.jks"
        printf '%s' "$SCHLUESSEL_PASS" > "$TMP/blockbridge.pass"
    )
    export SCHLUESSEL="$TMP/blockbridge.jks"
fi
[ -n "${SCHLUESSEL:-}" ] && [ -f "$SCHLUESSEL" ] || fehler "Signaturschlüssel fehlt (GitHub-Secrets BLOCKBRIDGE_SCHLUESSEL und BLOCKBRIDGE_PASSWORT)."

echo "== App bauen"
KERN_NEU=1 KERN="$WURZEL/kern" bash app/build.sh
rm -f "$TMP/blockbridge.jks" "$TMP/blockbridge.pass"
APK="app/build/BlockBridge-$NAME.apk"
[ -f "$APK" ] || fehler "APK fehlt: $APK"

# Nur der echte BlockBridge-Schlüssel darf Updates signieren – sonst lehnen die Apps sie ab.
ECHTER_SCHLUESSEL=e687887604a5fe8ae8e7c2c583565f70a3e543bbcbd9552823dba83972e0ff72
SIGNIERT=$("${ANDROID_SDK_ROOT}/build-tools/${BUILD_TOOLS:-36.1.0}/apksigner" verify --print-certs "$APK" 2> /dev/null |
    grep -oP 'Signer #1 certificate SHA-256 digest: \K[0-9a-f]+' || true)
[ "$SIGNIERT" = "$ECHTER_SCHLUESSEL" ] || fehler "APK ist mit dem falschen Schlüssel signiert (${SIGNIERT:-keiner})."
echo "Signatur stimmt: echter BlockBridge-Schlüssel. SHA-256 der APK: $(sha256sum "$APK" | cut -d' ' -f1)"

# ---------------------------------------------------------------- 5. Veröffentlichen
if [ "$TROCKEN" = 1 ]; then
    echo "TROCKEN: fertig gebaut ($APK), nichts veröffentlicht."
    exit 0
fi
gh release create "v$NAME" "$APK" --target "$(git rev-parse HEAD)" \
    --title "BlockBridge $NAME" --notes-file "$TMP/notizen.md"
echo "Veröffentlicht: BlockBridge $NAME."
