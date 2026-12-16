#!/bin/bash
# Minecraft-Wächter für BlockBridge
#
# Prüft, ob Gophertunnel (die Minecraft-Bibliothek) eine neuere Minecraft-Version kennt als
# BlockBridge. Wenn ja: holt die neuen Fassungen von Gophertunnel und go-nethernet, wendet
# BlockBridges Anpassungen (kern/patches/) an, erneuert kern/vendor/, baut, testet eine
# Beispiel-Konsole, erhöht die Version und – wenn der Signaturschlüssel da ist – baut die
# signierte APK, lädt den Stand hoch und veröffentlicht ein Release. Die Apps finden es dann
# über ihre Update-Suche. Geht etwas schief, entsteht ein GitHub-Issue (der Besitzer bekommt
# eine E-Mail).
#
# Läuft in GitHub Actions (.github/workflows/minecraft-waechter.yml), geht aber auch von Hand:
#   ANDROID_SDK_ROOT=… ANDROID_NDK_HOME=… kern/werkzeuge/waechter.sh
#
# Umgebung:
#   ERZWINGEN=1        auch ohne neue Minecraft-Version alles durchlaufen (Test, lädt nichts hoch)
#   TROCKEN=1          nichts hochladen, kein Release, kein Issue
#   SCHLUESSEL_B64     Signaturschlüssel (.jks) als Base64 (GitHub-Secret BLOCKBRIDGE_SCHLUESSEL)
#   SCHLUESSEL_PASS    Passwort dazu (GitHub-Secret BLOCKBRIDGE_PASSWORT)
#   GH_TOKEN           für Release und Issue (in GitHub Actions: github.token)
#   GO                 Go-Befehl (Standard: go)
set -uo pipefail
cd "$(dirname "$0")/../.."
WURZEL=$PWD
GO=${GO:-go}
TMP=$(mktemp -d)
SCHRITT="Start"
if [ "${ERZWINGEN:-0}" = 1 ]; then TROCKEN=1; fi
TROCKEN=${TROCKEN:-0}
ausgabe() { echo "$1=$2" >> "${GITHUB_OUTPUT:-/dev/null}"; }

fehler() {
    local text="Schritt „$SCHRITT“ ist gescheitert."
    echo "::error::$text"
    if [ "$TROCKEN" = 1 ] || [ -z "${GH_TOKEN:-}" ]; then
        echo "FEHLER: $text"
        exit 1
    fi
    local titel="Minecraft ${NEU_VER:-?}: automatische Anpassung gescheitert"
    if [ -z "$(gh issue list --state open --search "in:title \"$titel\"" --json number --jq '.[].number' 2>/dev/null)" ]; then
        {
            echo "@n0r3x Der Minecraft-Wächter wollte BlockBridge an Minecraft ${NEU_VER:-?} (Protokoll ${NEU_PROTO:-?}) anpassen."
            echo
            echo "**$text**"
            echo
            echo "Was tun: In einem neuen Claude-Chat die private Quellen-ZIP hochladen und schreiben:"
            echo "„Minecraft-Update, der Wächter ist gescheitert – bitte BlockBridge anpassen.“ Dazu den Link zu diesem Issue."
            echo
            echo "Protokoll des Laufs: ${GITHUB_SERVER_URL:-https://github.com}/${GITHUB_REPOSITORY:-n0r3x/blockbridge}/actions/runs/${GITHUB_RUN_ID:-}"
            echo
            echo '```'
            tail -n 40 "$TMP/letzter.log" 2>/dev/null
            echo '```'
        } > "$TMP/issue.md"
        gh issue create --title "$titel" --body-file "$TMP/issue.md" || true
    fi
    exit 1
}

# Führt einen Befehl aus, schreibt die Ausgabe mit und bricht bei Fehler mit Issue ab.
mach() {
    SCHRITT=$1
    shift
    echo "== $SCHRITT"
    if ! "$@" > "$TMP/letzter.log" 2>&1; then
        cat "$TMP/letzter.log"
        fehler
    fi
    tail -n 5 "$TMP/letzter.log"
}

wert() { # datei muster
    grep -oP "$2" "$1" | head -n 1
}

INFO=minecraft/protocol/info.go
ALT_PROTO=$(wert kern/vendor/github.com/sandertv/gophertunnel/$INFO 'CurrentProtocol = \K[0-9]+')
ALT_VER=$(wert kern/vendor/github.com/sandertv/gophertunnel/$INFO 'CurrentVersion = "\K[^"]+')

# ---------------------------------------------------------------- 1. Gibt es etwas Neues?
SCHRITT="Neueste Gophertunnel-Fassung holen"
git clone -q --depth 1 https://github.com/sandertv/gophertunnel "$TMP/gt" > "$TMP/letzter.log" 2>&1 || fehler
GT_COMMIT=$(git -C "$TMP/gt" rev-parse HEAD)
NEU_PROTO=$(wert "$TMP/gt/$INFO" 'CurrentProtocol = \K[0-9]+')
NEU_VER=$(wert "$TMP/gt/$INFO" 'CurrentVersion = "\K[^"]+')
echo "BlockBridge kennt Minecraft $ALT_VER (Protokoll $ALT_PROTO)."
echo "Gophertunnel kennt Minecraft $NEU_VER (Protokoll $NEU_PROTO), Stand $GT_COMMIT."
ausgabe minecraft "$NEU_VER"

if [ -z "$NEU_PROTO" ] || [ -z "$ALT_PROTO" ]; then
    SCHRITT="Protokollnummern lesen"
    fehler
fi
if [ "$NEU_PROTO" -le "$ALT_PROTO" ] && [ "${ERZWINGEN:-0}" != 1 ]; then
    echo "Nichts zu tun – BlockBridge ist auf dem neuesten Stand."
    ausgabe ergebnis nichts
    exit 0
fi

# ---------------------------------------------------------------- 2. Bibliotheken anpassen
SCHRITT="Neueste go-nethernet-Fassung bestimmen"
NN_COMMIT=$(git ls-remote https://github.com/df-mc/go-nethernet HEAD 2>"$TMP/letzter.log" | cut -f1)
[ -n "$NN_COMMIT" ] || fehler
echo "go-nethernet: $NN_COMMIT"

sed -i -E "s#^(hole gophertunnel sandertv/gophertunnel )[0-9a-f]{40} #\1$GT_COMMIT #" kern/third_party/hole.sh
sed -i -E "s#^(hole go-nethernet df-mc/go-nethernet )[0-9a-f]{40} #\1$NN_COMMIT #" kern/third_party/hole.sh
mach "Bibliotheken holen und BlockBridge-Anpassungen (Patches) anwenden" bash kern/third_party/hole.sh

# pion/webrtc in derselben Hauptversion wie go-nethernet (Dezember 2026: v4 → v5). Der eigene
# Quelltext nutzt nur, was in beiden gleich ist (Unterschiede fängt kern/rtcanpassung ab), darum
# reicht es, den Importpfad umzustellen.
umstellen_webrtc() {
    local neu alt
    neu=$(grep -oP 'github.com/pion/webrtc/\Kv[0-9]+' kern/third_party/go-nethernet/go.mod | head -n 1)
    alt=$(grep -rhoP --include=*.go '"github.com/pion/webrtc/\Kv[0-9]+' kern --exclude-dir=vendor --exclude-dir=third_party | head -n 1)
    echo "pion/webrtc: BlockBridge ${alt:-?}, go-nethernet ${neu:-?}"
    [ -n "$neu" ] && [ -n "$alt" ] || return 1
    [ "$neu" = "$alt" ] && return 0
    grep -rlZ --include=*.go "github.com/pion/webrtc/$alt" kern --exclude-dir=vendor --exclude-dir=third_party |
        xargs -0 sed -i -E "s#github.com/pion/webrtc/$alt([/\"])#github.com/pion/webrtc/$neu\1#g"
    echo "Importe auf pion/webrtc/$neu umgestellt."
}
mach "pion/webrtc-Version angleichen" umstellen_webrtc

pseudo() { # ordner → Go-Pseudo-Version des ausgecheckten Stands (wie „go list -m“ sie bildet)
    local d=$1 tag commit zeit
    commit=$(git -C "$d" rev-parse HEAD)
    tag=$(git -C "$d" tag --points-at HEAD | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -n 1)
    if [ -n "$tag" ]; then echo "$tag"; return; fi
    tag=$(git -C "$d" tag --merged HEAD | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+$' | sort -V | tail -n 1)
    zeit=$(TZ=UTC git -C "$d" log -1 --format=%cd --date=format-local:%Y%m%d%H%M%S)
    if [ -z "$tag" ]; then echo "v0.0.0-$zeit-${commit:0:12}"; return; fi
    local x=${tag#v}
    echo "v${x%.*}.$(( ${x##*.} + 1 ))-0.$zeit-${commit:0:12}"
}
SCHRITT="Versionsnummern der Bibliotheken bestimmen"
GT_VERSION=$(pseudo kern/third_party/gophertunnel)
NN_VERSION=$(pseudo kern/third_party/go-nethernet)
[ -n "$GT_VERSION" ] && [ -n "$NN_VERSION" ] || fehler
echo "go.mod: gophertunnel $GT_VERSION, go-nethernet $NN_VERSION"

cd kern
mach "go.mod aktualisieren" "$GO" mod edit -require=github.com/sandertv/gophertunnel@"$GT_VERSION" -require=github.com/df-mc/go-nethernet@"$NN_VERSION"
if [ "${WAECHTER_OHNE_NETZ:-0}" != 1 ]; then   # nur für Tests ohne Internet: vendor/ bleibt
    mach "Abhängigkeiten ordnen (go mod tidy)" env GOFLAGS=-mod=mod "$GO" mod tidy
    mach "kern/vendor erneuern (go mod vendor)" "$GO" mod vendor
fi
mach "Quelltext prüfen (go vet)" env GOFLAGS=-mod=vendor "$GO" vet ./...
mach "Kern bauen" env GOFLAGS=-mod=vendor "$GO" build -o "$TMP/kern" .
mach "Testkonsole bauen" env GOFLAGS=-mod=vendor "$GO" build -o "$TMP/testkonsole" ./testkonsole
cd "$WURZEL"

# ---------------------------------------------------------------- 3. Beispiel-Konsole
konsolentest() {
    # Der Kern endet, wenn seine Eingabe schließt – darum über „sleep“ offen halten.
    setsid bash -c 'sleep 120 | exec "$0" -relais 0 -port 17551 127.0.0.1:19132=Waechtertest' "$TMP/kern" \
        > "$TMP/kern.log" 2>&1 &
    local gruppe=$!
    sleep 3
    local ok=1
    timeout 60 "$TMP/testkonsole" -ziel 127.0.0.1:17551 -welt Waechtertest -ps5 > "$TMP/konsole.log" 2>&1 || ok=0
    kill -- -"$gruppe" 2> /dev/null
    wait "$gruppe" 2> /dev/null
    cat "$TMP/konsole.log"
    echo "--- Kern:"
    cat "$TMP/kern.log"
    [ $ok = 1 ] && grep -q "KONSOLE OK" "$TMP/konsole.log"
}
mach "Beispiel-Konsole tritt bei und wird weitergeschickt" konsolentest

# ---------------------------------------------------------------- 4. Version erhöhen
SCHRITT="Version erhöhen"
CODE=$(wert app/build.sh '^VERSION_CODE=\K[0-9]+')
NAME=$(wert app/build.sh '^VERSION_NAME=\K\S+')
NEU_CODE=$((CODE + 1))
if [[ $NAME =~ ^[0-9]+\.[0-9]+$ ]]; then
    NEU_NAME="$NAME.1"
elif [[ $NAME =~ ^(.*)\.([0-9]+)$ ]]; then
    NEU_NAME="${BASH_REMATCH[1]}.$((BASH_REMATCH[2] + 1))"
else
    fehler
fi
sed -i -E "s/^VERSION_CODE=[0-9]+$/VERSION_CODE=$NEU_CODE/; s/^VERSION_NAME=\S+$/VERSION_NAME=$NEU_NAME/" app/build.sh
sed -i -E "s/^const version = \"[^\"]+\"/const version = \"$NEU_NAME\"/" kern/main.go
python3 - "$NEU_NAME" "$NEU_VER" "$NEU_PROTO" <<'EOF'
import sys
name, ver, proto = sys.argv[1:]
p = 'CHANGELOG.md'
s = open(p, encoding='utf-8').read()
eintrag = f"## {name}\n- Automatisch angepasst an Minecraft {ver} (Protokoll {proto}) durch den Minecraft-Wächter.\n\n"
s = s.replace('# Änderungen\n\n', '# Änderungen\n\n' + eintrag, 1)
open(p, 'w', encoding='utf-8').write(s)
EOF
echo "Neue Version: $NEU_NAME (versionCode $NEU_CODE)"
ausgabe version "$NEU_NAME"

# ---------------------------------------------------------------- 5. APK bauen
if [ -n "${SCHLUESSEL_B64:-}" ] && [ -n "${SCHLUESSEL_PASS:-}" ]; then
    (
        umask 077
        printf '%s' "$SCHLUESSEL_B64" | base64 -d > "$TMP/blockbridge.jks"
        printf '%s' "$SCHLUESSEL_PASS" > "$TMP/blockbridge.pass"
    )
    export SCHLUESSEL="$TMP/blockbridge.jks"
    MIT_SCHLUESSEL=1
else
    MIT_SCHLUESSEL=0
    echo "Kein Signaturschlüssel hinterlegt – baue nur zur Probe (Testschlüssel)."
fi
mach "App bauen" env KERN_NEU=1 KERN="$WURZEL/kern" bash app/build.sh
APK="app/build/BlockBridge-$NEU_NAME.apk"
rm -f "$TMP/blockbridge.jks" "$TMP/blockbridge.pass"
[ -f "$APK" ] || { SCHRITT="App bauen (APK fehlt)"; fehler; }

# Nur der echte BlockBridge-Schlüssel darf Updates signieren – sonst lehnen die Apps sie ab.
ECHTER_SCHLUESSEL=e687887604a5fe8ae8e7c2c583565f70a3e543bbcbd9552823dba83972e0ff72
SIGNIERT=$("${ANDROID_SDK_ROOT}/build-tools/${BUILD_TOOLS:-36.1.0}/apksigner" verify --print-certs "$APK" 2>/dev/null |
    grep -oP 'Signer #1 certificate SHA-256 digest: \K[0-9a-f]+')
echo "Signiert mit Schlüssel ${SIGNIERT:-?}"
if [ "$MIT_SCHLUESSEL" = 1 ] && [ "$SIGNIERT" != "$ECHTER_SCHLUESSEL" ]; then
    SCHRITT="Signatur prüfen (das Secret BLOCKBRIDGE_SCHLUESSEL ist nicht der BlockBridge-Schlüssel)"
    fehler
fi
[ "$MIT_SCHLUESSEL" = 1 ] && echo "Signatur stimmt: echter BlockBridge-Schlüssel."

if [ "$TROCKEN" = 1 ]; then
    echo "TROCKEN: fertig gebaut ($APK), nichts hochgeladen."
    git -C "$WURZEL" diff --stat | tail -n 3
    ausgabe ergebnis probe
    exit 0
fi

if [ "$MIT_SCHLUESSEL" != 1 ]; then
    SCHRITT="Signaturschlüssel fehlt (GitHub-Secrets BLOCKBRIDGE_SCHLUESSEL und BLOCKBRIDGE_PASSWORT)"
    echo "Anpassung und Test haben geklappt, aber ohne Schlüssel gibt es kein Update." > "$TMP/letzter.log"
    fehler
fi

# ---------------------------------------------------------------- 6. Hochladen und veröffentlichen
SCHRITT="Stand hochladen"
git config user.name "BlockBridge Minecraft-Wächter"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git add -A kern app/build.sh CHANGELOG.md > "$TMP/letzter.log" 2>&1 || fehler
git commit -q -m "Automatisch: Anpassung an Minecraft $NEU_VER (BlockBridge $NEU_NAME)" > "$TMP/letzter.log" 2>&1 || fehler
git push origin HEAD > "$TMP/letzter.log" 2>&1 || fehler

SCHRITT="Release veröffentlichen"
cat > "$TMP/notizen.md" <<EOF
Neu in $NEU_NAME: automatisch angepasst an Minecraft $NEU_VER.
New in $NEU_NAME: automatically adapted to Minecraft $NEU_VER.

Diese Version hat der Minecraft-Wächter selbst gebaut und mit einer Beispiel-Konsole getestet.
Built by the Minecraft watcher and tested with a simulated console.

KEIN OFFIZIELLES MINECRAFT-PRODUKT. NICHT VON MOJANG ODER MICROSOFT GENEHMIGT ODER MIT IHNEN VERBUNDEN.
EOF
gh release create "v$NEU_NAME" "$APK" --target "$(git rev-parse HEAD)" \
    --title "BlockBridge $NEU_NAME" --notes-file "$TMP/notizen.md" > "$TMP/letzter.log" 2>&1 || fehler
echo "Veröffentlicht: BlockBridge $NEU_NAME für Minecraft $NEU_VER."
ausgabe ergebnis veroeffentlicht
