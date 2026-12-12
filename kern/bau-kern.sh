#!/bin/bash
# Baut den BlockBridge-Kern (Go) für Android-Handys (arm64) und den Emulator (x86_64).
# Braucht: Go >= 1.26 im PATH (oder GO=...), das Android-NDK (ANDROID_NDK_HOME).
# Alle Bibliotheken liegen in vendor/, es wird nichts aus dem Netz geladen.
# Aufruf: ./bau-kern.sh [zielordner]   (Standard: build/lib)
set -euo pipefail
cd "$(dirname "$0")"
GO=${GO:-go}
NDK=${ANDROID_NDK_HOME:?Bitte ANDROID_NDK_HOME auf das Android-NDK setzen}
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
ZIEL=${1:-build/lib}
export GOTOOLCHAIN=local GOFLAGS=-mod=vendor GOPROXY=off CGO_ENABLED=1 GOOS=android
# -checklinkname=0: wlynxg/anet greift auf Go-Interna zu (Netzwerkschnittstellen unter Android).
# max-page-size=16384: 16-KB-Speicherseiten (Pflicht für neue Android-Geräte und Google Play).
FLAGS=(-trimpath -buildmode=pie -ldflags="-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=16384")
mkdir -p "$ZIEL/arm64-v8a" "$ZIEL/x86_64"
GOARCH=arm64 CC=$TC/aarch64-linux-android26-clang "$GO" build "${FLAGS[@]}" -o "$ZIEL/arm64-v8a/libblockbridge.so" .
GOARCH=amd64 CC=$TC/x86_64-linux-android26-clang "$GO" build "${FLAGS[@]}" -o "$ZIEL/x86_64/libblockbridge.so" .
ls -la "$ZIEL"/*/libblockbridge.so
