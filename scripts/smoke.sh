#!/usr/bin/env bash
# Verify a built rootfs image without a device: unpack it in an arm64 Debian
# container, chroot into it and run tortix-init's control path end to end.
#
# Usage: scripts/smoke.sh [image.tar.zst]    (default: newest dist/tortix-debian13-*-arm64-*.tar.zst)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
IMAGE="${1:-$(ls -1 "$ROOT"/dist/tortix-debian13-*-arm64-*.tar.zst 2>/dev/null | sort | tail -1)}"
if [[ -z "${IMAGE:-}" || ! -f "$IMAGE" ]]; then
  echo "usage: $0 [image.tar.zst]   (no image found under dist/)" >&2
  exit 2
fi
# Docker needs an absolute path for bind mounts.
IMAGE="$(cd "$(dirname "$IMAGE")" && pwd)/$(basename "$IMAGE")"
echo ">> smoke test: $(basename "$IMAGE")"

# Privileged only so the container can chroot and mount /proc, /sys and /dev.
docker run --rm --privileged --platform linux/arm64 \
  -v "$IMAGE:/image.tar.zst:ro" \
  -v "$ROOT/scripts/smoke-inner.sh:/smoke-inner.sh:ro" \
  debian:trixie bash -euo pipefail -c '
    export DEBIAN_FRONTEND=noninteractive
    apt-get update -qq >/dev/null
    apt-get install -y -qq --no-install-recommends zstd >/dev/null
    ROOTFS=/mnt/rootfs
    mkdir -p "$ROOTFS"
    tar -I zstd -xpf /image.tar.zst -C "$ROOTFS"
    echo ">> unpacked: $(du -sh "$ROOTFS" | cut -f1)"
    specials=$(tar -I zstd -tvf /image.tar.zst | grep -c -E "^[cb]" || true)
    echo ">> device nodes in image: $specials (skipped by the installer; the app binds Android'"'"'s /dev)"
    mount -t proc proc "$ROOTFS/proc"
    mount -t sysfs sysfs "$ROOTFS/sys"
    mount --rbind /dev "$ROOTFS/dev"
    trap "umount -R $ROOTFS/dev $ROOTFS/sys $ROOTFS/proc 2>/dev/null || true" EXIT
    install -m 755 /smoke-inner.sh "$ROOTFS/tmp/smoke-inner.sh"
    chroot "$ROOTFS" /bin/bash /tmp/smoke-inner.sh
  '
