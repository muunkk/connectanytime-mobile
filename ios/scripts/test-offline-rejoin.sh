#!/bin/bash
# Tests, on this Mac, what the packet tunnel does through hours without a network. Compiles
# the real Tunnel/PacketTunnelProvider.swift with stand-ins for Dispatch, the clocks, the
# path monitor, the interface list, the Keychain and OpenConnect (offline-rejoin/World.swift),
# all in virtual time. Nothing leaves this Mac, and no Keychain item is touched.
# Usage: test-offline-rejoin.sh [ios folder to test, by default this one]
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
IOS="$(cd "${1:-$HERE/..}" && pwd)"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
SOURCES=()
# Everything in Tunnel, except what talks to notifications.
for f in "$IOS"/Tunnel/*.swift; do [ "$(basename "$f")" = RefusedStarts.swift ] || SOURCES+=("$f"); done
xcrun swiftc -swift-version 5 -Onone -suppress-warnings -module-name OfflineRejoin \
  -import-objc-header "$IOS/Tunnel/ocbridge.h" -o "$OUT/test" \
  "$HERE"/offline-rejoin/*.swift "${SOURCES[@]}"
"$OUT/test"
