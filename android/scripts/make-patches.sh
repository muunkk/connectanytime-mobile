#!/bin/bash
# Makes small update patches from earlier published APKs to a new one, and proves each one.
# Usage: scripts/make-patches.sh NEW.apk OLD.apk...   (see ../docs/releasing.md)
# Writes ConnectAnytime-<new>-from-<old versionCode>-<old SHA-256 start>.patch beside NEW.apk.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"
CLASSES=$(mktemp -d "${TMPDIR:-/tmp}/make-patches.XXXXXX")
trap 'rm -rf "$CLASSES"' EXIT
"${BIN}javac" -d "$CLASSES" "$ROOT/app/src/main/java/com/muunkk/connectanytime/PatchedApk.java" "$ROOT/scripts/MakePatch.java"
"${BIN}java" -cp "$CLASSES" com.muunkk.connectanytime.MakePatch "$@"
