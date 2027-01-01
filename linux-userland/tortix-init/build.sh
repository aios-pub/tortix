#!/usr/bin/env bash
# Build tortix-init for Linux arm64 and package it as a .deb, entirely inside a
# Debian 13 container so the binary matches the glibc of the rootfs it will run in.
#
# Usage: linux-userland/tortix-init/build.sh            (run from anywhere)
#        MIRROR=https://mirrors.ustc.edu.cn/debian linux-userland/tortix-init/build.sh
# Out:   dist/deb/tortix-init_<version>_arm64.deb
#        linux-userland/tortix-init/target/aarch64-unknown-linux-gnu/release/tortix-init
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
VERSION="$(sed -n 's/^version = "\(.*\)"/\1/p' "$HERE/Cargo.toml")"
OUT="$ROOT/dist/deb"
MIRROR="${MIRROR:-https://deb.debian.org/debian}"
mkdir -p "$OUT"

exec docker run --rm --platform linux/arm64 \
  -v "$ROOT:/work" \
  -w "/work/linux-userland/tortix-init" \
  -e VERSION="$VERSION" \
  -e MIRROR="$MIRROR" \
  debian:trixie bash -euo pipefail -c '
    export DEBIAN_FRONTEND=noninteractive
    # Pick a Debian mirror close by: deb.debian.org can be very slow from some places.
    # Over plain http because ca-certificates is installed by this very step.
    MIRROR="${MIRROR/https:/http:}"
    sed -i -e "s|http://deb.debian.org/debian-security|$MIRROR-security|g" \
           -e "s|http://deb.debian.org/debian|$MIRROR|g" \
           -e "s|http://deb.debian.org|$MIRROR|g" /etc/apt/sources.list.d/debian.sources
    apt-get update -qq >/dev/null
    apt-get install -y -qq --no-install-recommends cargo rustc ca-certificates dpkg-dev >/dev/null 2>&1
    echo ">> building with $(rustc --version)"
    export CARGO_TARGET_DIR=target/aarch64-unknown-linux-gnu
    cargo build --release 2>&1 | { if grep -q '^error'; then cat; exit 101; else tail -2; fi; }
    BIN="$CARGO_TARGET_DIR/release/tortix-init"
    test -x "$BIN"
    echo ">> packaging tortix-init $VERSION"
    TREE="$(mktemp -d)"
    mkdir -p "$TREE/DEBIAN"
    install -Dm755 "$BIN" "$TREE/usr/bin/tortix-init"
    ln -s tortix-init "$TREE/usr/bin/tortixctl"
    install -Dm644 /work/packaging/tortix-init/tortix-init.1 "$TREE/usr/share/man/man1/tortix-init.1"
    ln -s tortix-init.1 "$TREE/usr/share/man/man1/tortixctl.1"
    install -Dm644 /dev/null "$TREE/usr/share/doc/tortix-init/copyright"
    cat > "$TREE/DEBIAN/control" <<EOF
Package: tortix-init
Version: $VERSION
Section: admin
Priority: optional
Architecture: arm64
Maintainer: tortix developers <tortix@localhost>
Depends: libc6 (>= 2.41)
Description: userland init and service manager for tortix
 tortix-init is PID 1 of the tortix Linux userland on Android: it starts the
 configured services and the desktop session, keeps them running and stops
 everything on exit. tortixctl is its control client.
EOF
    cat > "$TREE/usr/share/doc/tortix-init/copyright" <<EOF
Format: https://www.debian.org/doc/packaging-manuals/copyright-format/1.0/
Files: *
Copyright: 2026 tortix developers
License: Apache-2.0
 Licensed under the Apache License, Version 2.0; you may not use this file except
 in compliance with the License. You may obtain a copy at
 https://www.apache.org/licenses/LICENSE-2.0
EOF
    printf "tortix-init (%s) unstable; urgency=medium\n\n  * Initial release.\n\n -- tortix developers <tortix@localhost>  %s\n" \
      "$VERSION" "$(date -R)" | gzip -9n > "$TREE/usr/share/doc/tortix-init/changelog.Debian.gz"
    dpkg-deb --build --root-owner-group "$TREE" "/work/dist/deb/tortix-init_${VERSION}_arm64.deb" >/dev/null
    rm -rf "$TREE"
    echo ">> wrote dist/deb/tortix-init_${VERSION}_arm64.deb"
  '
