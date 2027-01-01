# Third-party notices

This project's own code is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)** — see `LICENSE`. In addition to the usual copyleft terms, this means that anyone who modifies Tortix and offers it as a network service must make the modified source available to that service's users.
It builds on and ships with the following third-party components. Each is used
in its original, unmodified form (or with clearly marked patches) and remains
under its own license.

## Shipped inside the Android APK

| Component | License | How it is used | Source |
|---|---|---|---|
| proot (Termux fork, 5.1.107.106) | GPL-2.0 | Built as a standalone executable and shipped as `libproot.so` inside the APK; runs as its own process, no code linkage with this project | https://github.com/termux/proot (pin + SHA-256 in `runtime/proot/build.sh`) |
| talloc (2.6.0) | LGPL-3.0-or-later | Statically linked into the proot binary above | https://www.samba.org/ftp/talloc/ |
| zstd-jni (1.5.7-4, aar) | BSD-2-Clause | Image decompression in the installer | https://github.com/luben/zstd-jni |
| commons-compress (1.28.0) | Apache-2.0 | tar parsing in the installer | https://commons.apache.org/proper/commons-compress/ |

The Android app itself (Kotlin/Compose) additionally depends on standard
Apache-2.0 / AOSP libraries (AndroidX, Compose, Kotlin stdlib, JDK).

The proot binary is GPL-2.0. The corresponding complete source code is available
at the URL above at the exact pinned revision recorded in `runtime/proot/build.sh`;
our talloc compatibility shim is part of this repository
(`runtime/proot/talloc-compat/`).

## Installed into the Linux rootfs (Debian 13 packages)

Everything in the rootfs comes from the Debian archive or, for the items below,
from the respective upstream project. They are standard packages installed by
`apt`/`dpkg` at image build time and covered by their own Debian-maintained
licenses:

- Chromium (default browser), Firefox ESR, Xfce 4.20, Fcitx5, OpenSSH, git,
  GNU toolchain, Python 3, rustup-managed Rust (see below), Xfce/GTK stack,
  Noto fonts, TigerVNC (GPL-2.0), websockify (LGPL-3.0-or-later),
  noVNC (MPL-2.0), and their dependencies.
- Rust is installed at image build time with `rustup` following the tutorial at
  https://rsproxy.cn (rustup/crates.io mirror); the toolchain itself is
  distributed under its own licenses (MIT/Apache-2.0 for rustc/cargo).

`deb`-packaged first-party component:

- tortix-init (AGPL-3.0) — source in `linux-userland/tortix-init/`, packaged
  by `linux-userland/tortix-init/build.sh`.

## Used as separate companion apps / external tools (not shipped here)

| Component | License | Relationship |
|---|---|---|
| Termux:X11 | GPL-3.0 | Optional display companion app for the "on-device desktop" mode; installed by the user separately, communicated with over the standard X11 protocol only. No code linkage. |
| Android SDK / NDK tools | Their respective licenses | Build-time only |

## Trademarks

The names of third-party products mentioned in this repository (Debian,
Android, Chromium, Firefox, Termux, Microsoft Edge, etc.) belong to their
respective owners. This project is not affiliated with, endorsed by, or
sponsored by any of them.
