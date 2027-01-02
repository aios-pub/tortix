#!/bin/bash
# Runs inside the freshly bootstrapped chroot (with /proc, /sys and /dev mounted)
# and turns a plain Debian into an tortix image. Invoked by rootfs/internal/build.sh.
set -euo pipefail
: "${MIRROR:?}" "${VARIANT:?}" "${VERSION:?}"
export DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8

echo ">> [inside] apt sources"
rm -f /etc/apt/sources.list
apt-get update -qq

if [[ -f /tortix-build/tortix-init.deb ]]; then
  echo ">> [inside] installing tortix-init"
  dpkg -i /tortix-build/tortix-init.deb
else
  echo ">> [inside] WARNING: tortix-init package not provided, skipping"
fi

echo ">> [inside] locales"
sed -i -E 's/^# *(zh_CN|zh_TW|zh_HK|en_US|en_GB|ja_JP)\.UTF-8 /\1.UTF-8 /' /etc/locale.gen
grep -E '^[a-z]{2}_[A-Z]{2}\.UTF-8' /etc/locale.gen || echo "zh_CN.UTF-8 UTF-8" > /etc/locale.gen
locale-gen
update-locale LANG=zh_CN.UTF-8
# A Chinese desktop with English-friendly sort order stays predictable for scripts.
update-locale LC_COLLATE=C.UTF-8 2>/dev/null || true

echo ">> [inside] time zone, hostname, hosts"
echo "Asia/Shanghai" > /etc/timezone
ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime
echo "tortix" > /etc/hostname
cat > /etc/hosts <<'EOF'
127.0.0.1	localhost
::1		localhost ip6-localhost ip6-loopback
ff02::1		ip6-allnodes
ff02::2		ip6-allrouters
EOF

echo ">> [inside] user"
# proot presents the Android app as "root" inside; give that account a normal-looking home.
sed -i -E 's|^root:[^:]*:0:0:[^:]*:/root:|root:*:0:0:tortix user:/home/tortix:|' /etc/passwd
install -d -m 755 /home/tortix
if ! ls -A /home/tortix | grep -q .; then
  cp -a /etc/skel/. /home/tortix/
fi

echo ">> [inside] release information"
install -d /usr/share/tortix
cat > /etc/tortix-release <<EOF
NAME="tortix (Debian 13)"
VERSION="$VERSION"
VARIANT="$VARIANT"
ID=tortix
EOF

echo ">> [inside] default applications"
if [[ -x /usr/bin/firefox-esr ]]; then
  update-alternatives --set x-www-browser /usr/bin/firefox-esr >/dev/null 2>&1 || true
fi

# Chromium is the developer browser (see variants/desktop.list: Edge has no
# official arm64 Linux build). Make it the default and add the proot flag:
# Chromium's sandbox needs user namespaces, which proot cannot provide, so the
# browser must start with --no-sandbox. Debian's launcher sources /etc/chromium.d.
if [[ -x /usr/bin/chromium ]]; then
  echo ">> [inside] chromium as default browser"
  cat > /etc/chromium.d/tortix-proot.sh <<'EOF'
# proot has no user namespaces: Chromium's sandbox cannot start without this.
CHROMIUM_FLAGS="$CHROMIUM_FLAGS --no-sandbox --no-first-run"
EOF
  chmod 644 /etc/chromium.d/tortix-proot.sh
  update-alternatives --set x-www-browser /usr/bin/chromium >/dev/null 2>&1 || true
  install -d /etc/xdg
  cat > /etc/xdg/mimeapps.list <<'EOF'
[Default Applications]
x-scheme-handler/http=chromium.desktop
x-scheme-handler/https=chromium.desktop
text/html=chromium.desktop
application/xhtml+xml=chromium.desktop
EOF
fi

# Rust via rustup, through the rsproxy.cn mirror (China-friendly), following that
# service's getStarted tutorial. Installed system-wide (single-user system): the
# toolchain lives in /usr/local/{rustup,cargo}, /usr/local/bin holds the proxies,
# and CARGO_HOME/RUSTUP_HOME are baked into the tortix environment so `rustup
# update` keeps using the mirror on the device. Only in the dev variant.
if [[ "$VARIANT" == dev ]]; then
  echo ">> [inside] rust via rsproxy.cn"
  RUSTUP_MIRROR="${RUSTUP_MIRROR:-https://rsproxy.cn}"
  export RUSTUP_MIRROR
  # Build-time downloads may use a different mirror than the one baked into the
  # image (e.g. official servers from CI runners, rsproxy for devices).
  RUSTUP_FETCH_MIRROR="${RUSTUP_FETCH_MIRROR:-$RUSTUP_MIRROR}"
  export RUSTUP_DIST_SERVER="$RUSTUP_FETCH_MIRROR"
  export RUSTUP_UPDATE_ROOT="$RUSTUP_FETCH_MIRROR/rustup"
  export RUSTUP_HOME=/usr/local/rustup CARGO_HOME=/usr/local/cargo
  # All build artifacts land here, whatever directory the project lives in: phone
  # projects are often on /sdcard (FUSE, slow), this stays on the fast data
  # partition. Overridable per project with .cargo/config.toml or the variable.
  export CARGO_TARGET_DIR=/usr/local/cargo/target
  install -d -m 755 "$CARGO_TARGET_DIR"
  # rustup-init refuses to run when $HOME differs from the passwd home of the uid
  # (it thinks it is being run through sudo); passwd already points at /home/tortix.
  export HOME=/home/tortix
  # Mirror fallback chain: the requested mirror first, then rsproxy, then official.
  # The bootstrap script URL differs per mirror: static.rust-lang.org has NO
  # /rustup-init.sh (its official entry point is https://sh.rustup.rs) - hitting
  # that path 404s deterministically and used to break every dev-image build on
  # CI when the official mirror was requested.
  curl_ok=0
  for m in "$RUSTUP_FETCH_MIRROR" "https://rsproxy.cn" "https://static.rust-lang.org"; do
    echo "   trying rustup mirror: $m"
    case "$m" in
      *static.rust-lang.org*) script="https://sh.rustup.rs" ;;
      *) script="$m/rustup-init.sh" ;;
    esac
    if curl --retry 2 --connect-timeout 25 --proto '=https' --tlsv1.2 -sSf "$script" -o /tmp/rustup-init.sh; then
      curl_ok=1
      export RUSTUP_DIST_SERVER="$m"
      export RUSTUP_UPDATE_ROOT="$m/rustup"
      break
    fi
  done
  if [ "$curl_ok" != 1 ]; then echo "   all rustup mirrors failed" >&2; exit 1; fi
  sh /tmp/rustup-init.sh -y --default-toolchain stable --profile minimal --no-modify-path >/tmp/rustup.log
  tail -2 /tmp/rustup.log
  install -d /usr/local/bin
  # minimal profile ships rustc/cargo only; link whatever exists (rustdoc/rustfmt
  # appear when the profile grows or after `rustup component add`).
  for b in rustup rustc cargo rustdoc rustfmt; do
    if [ -f "$CARGO_HOME/bin/$b" ]; then ln -snf "$CARGO_HOME/bin/$b" "/usr/local/bin/$b"; fi
  done
  # crates.io mirror, verbatim from the rsproxy.cn tutorial (sparse protocol).
  cat > "$CARGO_HOME/config.toml" <<'EOF'
[source.crates-io]
replace-with = 'rsproxy-sparse'
[source.rsproxy]
registry = "https://rsproxy.cn/crates.io-index"
[source.rsproxy-sparse]
registry = "sparse+https://rsproxy.cn/index/"
[registries.rsproxy]
index = "https://rsproxy.cn/crates.io-index"
[registries.rsproxy-sparse]
index = "sparse+https://rsproxy.cn/index/"
[net]
git-fetch-with-cli = true
EOF
  cat > /etc/profile.d/00-rust.sh <<EOF
# Rust toolchain (system-wide rustup install) through the rustup mirror chosen
# at image build time (default: rsproxy.cn).
export RUSTUP_HOME=/usr/local/rustup
export CARGO_HOME=/usr/local/cargo
# Build artifacts of every project collect here (see rootfs/internal/inside.sh).
export CARGO_TARGET_DIR=/usr/local/cargo/target
export RUSTUP_DIST_SERVER="$RUSTUP_MIRROR"
export RUSTUP_UPDATE_ROOT="$RUSTUP_MIRROR/rustup"
EOF
  chmod 644 /etc/profile.d/00-rust.sh
  # Non-login sessions (ssh remote commands, VS Code Remote) skip profile.d but do
  # get /etc/environment through PAM, so the rustup proxies find their toolchain.
  cat >> /etc/environment <<'EOF'
RUSTUP_HOME=/usr/local/rustup
CARGO_HOME=/usr/local/cargo
CARGO_TARGET_DIR=/usr/local/cargo/target
RUSTUP_DIST_SERVER=https://rsproxy.cn
RUSTUP_UPDATE_ROOT=https://rsproxy.cn/rustup
EOF
  # The session environment from tortix-init: makes cargo/rustup work in every
  # process, not only in login shells. [env] is the last table of this file.
  cat >> /etc/tortix/tortix.conf <<'EOF'
RUSTUP_HOME = "/usr/local/rustup"
CARGO_HOME = "/usr/local/cargo"
CARGO_TARGET_DIR = "/usr/local/cargo/target"
RUSTUP_DIST_SERVER = "$RUSTUP_MIRROR"
RUSTUP_UPDATE_ROOT = "$RUSTUP_MIRROR/rustup"
EOF
  echo "   $(rustc --version) / $(cargo --version)"
  # Prove both mirrors work from the build host: std-only build (offline) and a
  # crates.io fetch through the sparse index. Cargo's cache dir for a custom
  # sparse source carries a hash suffix, so assert on the crate files themselves.
  cargo new /tmp/hello-rs --bin --vcs none >/dev/null
  # The build must land in CARGO_TARGET_DIR, not in the project directory.
  (cd /tmp/hello-rs && cargo build --offline -q && "$CARGO_TARGET_DIR/debug/hello-rs")
  test -x "$CARGO_TARGET_DIR/debug/hello-rs" && test ! -e /tmp/hello-rs/target \
    && echo "   target dir redirection: ok"
  (cd /tmp/hello-rs && printf 'serde = "1"\n' >> Cargo.toml && cargo fetch -q)
  n=$(find "$CARGO_HOME/registry" -name 'serde-*.crate' 2>/dev/null | wc -l)
  if [ "$n" -ge 1 ]; then
    echo "   crates.io via rsproxy: ok ($n serde crate$( [ "$n" -gt 1 ] && echo s) cached)"
  else
    echo "   WARNING: no serde crate in the cargo cache" >&2
    exit 1
  fi
  rm -rf /tmp/hello-rs
fi

echo ">> [inside] recording package manifest"
dpkg-query -W -f='${Package}\t${Version}\n' | sort > /usr/share/tortix/packages.txt

echo ">> [inside] cleanup"
# machine-id is generated per device by tortix-init on first boot.
: > /etc/machine-id
rm -f /var/lib/dbus/machine-id
# The Android host bind-mounts its own resolver configuration over this file.
printf 'nameserver 223.5.5.5\nnameserver 1.1.1.1\n' > /etc/resolv.conf
apt-get clean
rm -rf /var/lib/apt/lists/* /var/cache/apt/archives/*.deb /var/cache/apt/archives/partial/*
rm -rf /tmp/* /var/tmp/* /run/* /var/log/apt/* /var/log/dpkg.log* /var/log/alternatives.log*
# Documentation of the largest packages; the image stays usable without it.
rm -rf /usr/share/doc/*/examples /usr/share/doc/*/html 2>/dev/null || true
find /usr/share/doc -type f \( -name '*.pdf' -o -name '*.ps' -o -name '*.js' -o -name '*.css' \) -delete 2>/dev/null || true
find /usr/share/doc /usr/share/man -type f ! -name '*.gz' -exec gzip -9n {} + 2>/dev/null || true
echo ">> [inside] image ready: $(dpkg-query -W | wc -l | tr -d ' ') packages, $(du -sh / | cut -f1)"
