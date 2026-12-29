#!/bin/bash
# Builds the patched OpenConnect for this Mac and runs Vendor/tests/strap-cookie-test.c.
# Needs Homebrew's openssl@3.5 (the Android build uses OpenSSL 3.5.10) and the
# Command Line Tools. Builds in Vendor/src/build-host, which Git ignores.
set -euo pipefail
cd "$(dirname "$0")/../Vendor"
source ../../shared/host-tests.sh
run_test patched ../../shared/dns-cancel-test.c -Werror -Wno-deprecated-declarations -DTEST_ANDROID
