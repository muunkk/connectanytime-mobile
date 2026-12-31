#!/bin/bash
# Tests, on this Mac, when the tunnel reconnects after a network change, and that trying
# early costs nothing: Vendor/tests/early-reconnect-test.swift, which runs the tunnel's real
# PacketTunnelProvider.swift with stand-ins for iOS, the network and OpenConnect. Needs only
# Xcode, not the libraries. Takes about 20 s after compiling: the cases run in real time,
# side by side.
#   scripts/test-early-reconnect.sh [<another checkout's ios folder>]
# SANITIZE=thread or SANITIZE=address builds it with that sanitizer.
set -euo pipefail
cd "$(dirname "$0")/.."
SRC="${1:-$PWD}" OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
cp Vendor/tests/early-reconnect-test.swift "$OUT/main.swift" # top-level code has to be in main.swift
xcrun --sdk macosx swiftc -O -g ${SANITIZE:+-sanitize=$SANITIZE} -swift-version 5 -suppress-warnings \
  -target arm64-apple-macos15.4 -module-name EarlyReconnectTest -import-objc-header "$SRC/Tunnel/Tunnel-Bridging-Header.h" \
  "$SRC"/Tunnel/*.swift "$SRC"/Shared/*.swift Vendor/tests/early-reconnect-shims.swift "$OUT/main.swift" -o "$OUT/test"

cases=$("$OUT/test" list)
pids=()
for c in $cases; do "$OUT/test" "$c" > "$OUT/$c.txt" 2>&1 & pids+=($!); done
i=0 failed=0
for c in $cases; do
  code=0; wait "${pids[$i]}" || code=$?
  i=$((i + 1))
  echo "== $c"; cat "$OUT/$c.txt"
  [ "$code" -eq 0 ] || { failed=$((failed + 1)); [ "$code" -eq 1 ] || echo "FAIL exited with $code"; }
done
echo "$((i - failed)) of $i cases passed"
[ "$failed" -eq 0 ]
