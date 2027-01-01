#!/bin/bash
# Container-side build: installs mmdebstrap, runs it, and hands over to inside.sh
# for the chroot customisation. Invoked by rootfs/build.sh; do not run directly.
set -euo pipefail
: "${MIRROR:?}" "${VARIANT:?}" "${VERSION:?}" "${IMAGE:?}"
export DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8

echo ">> [build] installing build tools"
# The toolchain comes from the same mirror as the rootfs: deb.debian.org can be very
# slow. Over plain http because ca-certificates is installed by this very step.
TOOL_MIRROR="${MIRROR/https:/http:}"
sed -i -e "s|http://deb.debian.org/debian-security|$TOOL_MIRROR-security|g" \
       -e "s|http://deb.debian.org/debian|$TOOL_MIRROR|g" /etc/apt/sources.list.d/debian.sources
apt-get update -qq
apt-get install -y -qq --no-install-recommends mmdebstrap ca-certificates zstd >/dev/null

# Expand a variant list: "@name" includes variants/name.list, comments and blanks are dropped.
expand() {
  local file="$1" line
  while IFS= read -r line || [[ -n "$line" ]]; do
    line="${line%%#*}"
    line="$(printf '%s' "$line" | tr -d '\r' | tr -d '[:space:]')"
    [[ -z "$line" ]] && continue
    if [[ "$line" == @* ]]; then
      expand "/rootfs/variants/${line#@}.list"
    else
      echo "$line"
    fi
  done < "$file"
}
INCLUDE="$(expand "/rootfs/variants/$VARIANT.list" | sort -u | paste -sd,)"
echo ">> [build] $VARIANT: $(printf '%s' "$INCLUDE" | tr ',' '\n' | wc -l | tr -d ' ') packages requested"

mkdir -p /out
# Debian sources for the image, rendered with the chosen mirror.
sed "s|@MIRROR@|$MIRROR|g" /rootfs/internal/debian.sources.in > /tmp/debian.sources

# Hooks are shell snippets run by mmdebstrap with $1 = chroot directory. The overlay
# lands first so inside.sh can adjust what it needs on top of it.
BUILD_HOOKS=(
  "--customize-hook=cp -a /rootfs/overlay/. \$1/"
  "--customize-hook=install -D -m 644 /tmp/debian.sources \$1/etc/apt/sources.list.d/debian.sources"
  "--customize-hook=rm -f \$1/etc/apt/sources.list"
  "--customize-hook=install -d -m 755 \$1/tortix-build"
)
if [[ -f /tortix-init.deb ]]; then
  BUILD_HOOKS+=("--customize-hook=install -D -m 644 /tortix-init.deb \$1/tortix-build/tortix-init.deb")
fi
BUILD_HOOKS+=(
  "--customize-hook=install -D -m 755 /rootfs/internal/inside.sh \$1/tortix-build/inside.sh"
  "--customize-hook=env MIRROR=$MIRROR VARIANT=$VARIANT VERSION=$VERSION RUSTUP_FETCH_MIRROR=$RUSTUP_FETCH_MIRROR chroot \$1 /bin/bash /tortix-build/inside.sh"
  "--customize-hook=rm -rf \$1/tortix-build"
)

# Flat tar on stdout (no top-level directory), compressed on the fly:
# `tar -C <rootfs> -xpf image.tar.zst` is all the device has to do.
# No --long mode: its 1 GB window exceeds what default decompressors accept,
# including zstd-jni in the Android app.
mmdebstrap \
  --mode=root \
  --variant=apt \
  --architectures=arm64 \
  --include="$INCLUDE" \
  --aptopt=Acquire::Retries=3 \
  --aptopt=Acquire::http::Timeout=60 \
  "${BUILD_HOOKS[@]}" \
  trixie - "$MIRROR" | zstd -T0 -19 -q -f -o "/out/$IMAGE"

echo ">> [build] done: $(du -h "/out/$IMAGE" | cut -f1)"
