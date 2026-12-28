# Sourced from the platform test scripts, in Vendor, with set -euo pipefail.
export LC_ALL=C # the patches apply in the order build-deps.sh uses
source ../../shared/patches.sh
TARBALL=src/openconnect-9.21.tar.gz
[ -f "$TARBALL" ] || { echo "Run Vendor/build-deps.sh first: it downloads OpenConnect."; exit 1; }
OSSL="$(brew --prefix openssl@3.5 2>/dev/null || brew --prefix openssl@3)"
SDK="$(xcrun --show-sdk-path)"
HOST="$PWD/src/build-host"

# build <name> <patch>...: OpenConnect with those patches in src/build-host/<name>,
# built again only when they change.
build() {
  local work="$HOST/$1" sum
  shift
  local oc="$work/openconnect-9.21"
  sum=$(cat "$@" | shasum -a 256 | awk '{print $1}')
  if [ "$(cat "$work/build.sha256" 2>/dev/null || true)" != "$sum" ]; then
    rm -rf "$work" && mkdir -p "$work"
    tar -xzf "$TARBALL" -C "$work"
    for p in "$@"; do patch -d "$oc" -p1 --forward -s < "$p"; done
    (cd "$oc"
      OPENSSL_CFLAGS="-I$OSSL/include" OPENSSL_LIBS="-L$OSSL/lib -lssl -lcrypto" \
      LIBXML2_CFLAGS="-I$SDK/usr/include/libxml2" LIBXML2_LIBS="-lxml2" ZLIB_CFLAGS=" " ZLIB_LIBS="-lz" \
      CC=/usr/bin/clang ./configure --enable-static --disable-shared --disable-nls --disable-docs \
        --without-gnutls --with-openssl --without-libpskc --without-stoken --without-libpcsclite \
        --without-libproxy --without-gssapi --without-lz4 --without-java \
        --with-vpnc-script=/var/empty/vpnc-script >"$work/build.log" 2>&1 &&
      make -j"$(sysctl -n hw.ncpu)" libopenconnect.la >>"$work/build.log" 2>&1) ||
      { echo "Building OpenConnect in $work failed:"; tail -20 "$work/build.log"; exit 1; }
    echo "$sum" > "$work/build.sha256"
  fi
  grep -q 'define HAVE_HPKE_SUPPORT 1' "$oc/config.h" || { echo "OpenConnect built without STRAP support"; exit 1; }
}


# Compile the HTTP loop and session tests against this platform's actual patches.
run_test() {
  local oc="$HOST/$1/openconnect-9.21" src="$2" out="$HOST/$1/$(basename "$2" .c)"
  shift 2
  /usr/bin/clang -g -Wall -Wno-unused-function "$@" -I"$oc" -I"$oc/json" -I"$OSSL/include" -I"$SDK/usr/include/libxml2" \
    "$src" "$oc/.libs/libopenconnect.a" -L"$OSSL/lib" -lssl -lcrypto -lxml2 -lz -liconv -o "$out" || return 2
  "$out"
}

build patched "${PATCHES[@]}"
run_test patched ../../shared/http-retry-test.c -Werror
run_test patched tests/strap-cookie-test.c
run_test patched ../../shared/patches/cstp-queue-test.c -Werror
run_test patched ../../shared/patches/cstp-queue-test.c -Werror \
  -Dqueue_new_packet=fail_copy "$HOST/patched/openconnect-9.21/cstp.c"
