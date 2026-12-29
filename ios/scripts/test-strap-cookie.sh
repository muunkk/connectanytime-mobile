#!/bin/bash
# Tests, on this Mac, that a saved session can be rejoined: OpenConnect hands the server a
# new key for the session (STRAP) on every reconnect, and the saved cookie has to carry it.
# Builds OpenConnect with shared and iOS patches and runs against it:
#   Vendor/tests/strap-cookie-test.c     openconnect-strap-cookie.patch itself
#   Vendor/tests/bridge-session-test.c   Tunnel/ocbridge.c's saved session, end to end
#                                        against a server that enforces the key; then
#                                        again under ThreadSanitizer
# Then the negative control: both against OpenConnect without that patch, where they have
# to fail, since a test that passes either way proves nothing.
# Needs Homebrew's openssl@3 (3.5, as the iOS build uses), the Command Line Tools, and
# the OpenConnect tarball that Vendor/build-deps.sh downloads. Builds in
# Vendor/src/build-host, which Git ignores.
set -euo pipefail
cd "$(dirname "$0")/../Vendor"
source ../../shared/host-tests.sh

bridge_test() {
  local build="$1"
  shift
  run_test "$build" tests/bridge-session-test.c -Wno-deprecated-declarations -I../Tunnel \
    -framework Security -framework CoreFoundation "$@"
}

# must_fail <test> <name> [flag]...: 1 is a test's own "checks failed"; anything else is a
# crash or a build that failed (2, so it can't pass for a failed check).
must_fail() {
  local code=0
  "$@" || code=$?
  [ "$code" -eq 1 ] || { echo "The negative control didn't fail the way it should (exit $code)"; exit 1; }
}

STRAP=patches/openconnect-strap-cookie.patch
[ -f "$STRAP" ] || { echo "$STRAP is missing"; exit 1; }
OTHERS=()
for p in "${PATCHES[@]}"; do [ "$p" = "$STRAP" ] || OTHERS+=("$p"); done

echo
echo "== The bridge's saved session (bridge-session-test.c), on the same build"
bridge_test patched

echo
echo "== The same under ThreadSanitizer (the snapshot is read while OpenConnect reconnects)"
bridge_test patched -fsanitize=thread | tail -n 1

echo
echo "== Negative control: without openconnect-strap-cookie.patch, checks have to fail"
build unpatched "${OTHERS[@]}"
must_fail run_test unpatched tests/strap-cookie-test.c -DWITHOUT_STRAP_PATCH
echo
must_fail bridge_test unpatched -DWITHOUT_STRAP_PATCH

echo
echo "OK: both pass with the patch and fail without it"

run_test patched ../../shared/dns-cancel-test.c -Werror -Wno-deprecated-declarations \
  -framework Security -framework CoreFoundation
