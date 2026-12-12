#!/bin/bash
# Holt die beiden angepassten Bibliotheken in genau der Fassung, auf der BlockBridge aufbaut,
# und wendet die Patches aus ../patches an. Nur nötig, wenn vendor/ neu erzeugt werden soll
# (z. B. nach einem Minecraft-Update): danach im Ordner kern/  `go mod tidy && go mod vendor`.
set -euo pipefail
cd "$(dirname "$0")"
hole() { # ordner url commit patch
    rm -rf "$1"
    git clone -q https://github.com/"$2" "$1"
    git -C "$1" checkout -q "$3"
    git -C "$1" apply ../../patches/"$4"
    echo "$1: $3 + $4"
}
hole gophertunnel sandertv/gophertunnel cd60f72a0082432c58772131becb78b4bfe57de1 gophertunnel.patch
hole go-nethernet df-mc/go-nethernet 4181f32a84defb699e1f9edd32237d010bbe90b2 go-nethernet.patch
