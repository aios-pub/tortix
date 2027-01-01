#!/usr/bin/env bash
# Build a Debian 13 (trixie) arm64 rootfs image for tortix inside Docker.
#
# Usage:  rootfs/build.sh [variant]        variant = base | desktop | dev   (default: desktop)
# Env:    MIRROR    Debian mirror base URL (default: https://deb.debian.org/debian);
#                   the security archive is expected at "${MIRROR}-security"
#         VERSION   image version tag (default: git describe, or "dev")
#         INIT_DEB  tortix-init package to install (default: newest dist/deb/tortix-init_*_arm64.deb)
# Out:    dist/tortix-debian13-<variant>-arm64-<version>.tar.zst (+ .sha256, manifest.json)
#
# The container runs privileged: mmdebstrap's root mode needs to mount /proc, /sys
# and /dev inside the chroot. Everything it executes comes from this repository.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VARIANT="${1:-desktop}"
if [[ "$VARIANT" != base && "$VARIANT" != desktop && "$VARIANT" != dev ]]; then
  echo "usage: $0 [base|desktop|dev]" >&2
  exit 2
fi

export MIRROR="${MIRROR:-https://deb.debian.org/debian}"
export VARIANT
if [[ -z "${VERSION:-}" ]]; then
  VERSION="$(git -C "$ROOT" describe --always --dirty 2>/dev/null || echo dev)"
fi
export VERSION
export IMAGE="tortix-debian13-${VARIANT}-arm64-${VERSION}.tar.zst"

# The newest tortix-init package that was built; optional but strongly recommended.
INIT_DEB="${INIT_DEB-$(ls -1 "$ROOT"/dist/deb/tortix-init_*_arm64.deb 2>/dev/null | sort -V | tail -1 || true)}"

mkdir -p "$ROOT/dist"
MOUNTS=(-v "$ROOT/rootfs:/rootfs:ro" -v "$ROOT/dist:/out")
if [[ -n "$INIT_DEB" && -f "$INIT_DEB" ]]; then
  MOUNTS+=(-v "$INIT_DEB:/tortix-init.deb:ro")
  echo ">> tortix-init package: $(basename "$INIT_DEB")"
else
  echo ">> WARNING: no tortix-init package found (run linux-userland/tortix-init/build.sh first); the image will not contain it"
fi

echo ">> building $IMAGE from $MIRROR"
docker run --rm --privileged --platform linux/arm64 \
  "${MOUNTS[@]}" \
  -e MIRROR -e VARIANT -e VERSION -e IMAGE -e RUSTUP_FETCH_MIRROR \
  debian:trixie bash /rootfs/internal/build.sh

echo ">> wrote dist/$IMAGE"
