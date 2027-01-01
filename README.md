# Tortix

English | [简体中文](README.zh-CN.md)

**Debian 13 GNU/Linux that runs on phones and tablets as a regular Android app — no root required.**
It boots straight into an Xfce desktop with Android hidden away as much as possible — turning the
tablet in your bag into a Linux machine.
The desktop can be shown on the device screen (Termux:X11) or served from an Xvnc inside Linux and
operated from any browser (the web desktop).

An original open-source project (AGPL-3.0): the proot runtime, the userland init, the host app
and the image build pipeline are all home-grown. Third-party components (Termux:X11, proot,
Chromium, …) are used as separate processes or standard packages — see
[`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) for licenses.

Design documents: [`docs/PLAN.md`](docs/PLAN.md) (goals / architecture / roadmap) and
[`docs/TECH_STACK.md`](docs/TECH_STACK.md) (choices & licenses).

## How it works

```
Android (host, SELinux enforcing, regular app permissions)
└─ Our app (targetSdk 28)
   ├─ Kotlin host: image install, start, stop, logs, display mode
   ├─ XServerLauncher ──app_process──▶ Termux:X11's X server (runs in this app's process, socket on shared /tmp)   ← on-device desktop
   ├─ proot (Termux fork, statically linked talloc, depends only on bionic)
   │   └─ Debian 13 rootfs (flat tar.zst in app-private storage)
   │       └─ tortix-init (Rust): systemd replacement — starts services, launches Xfce, serves tortixctl
   │           ├─ display = on-device desktop: Xfce on DISPLAY=:0 (Termux:X11)
   │           └─ display = web desktop: Xvnc :1 + websockify/noVNC :6080, Xfce on DISPLAY=:1     ← browser
   └─ PulseAudio server (Android side) ◀── Linux side has clients only; PULSE_SERVER points to shared /run/tortix
```

A few decisive choices (details in `docs/TECH_STACK.md`):

- **proot**: under SELinux enforcing a regular app cannot mount anything, and namespace containers
  are not viable on stock devices — proot is the only zero-configuration route.
- **targetSdk 28**: any higher targetSdk forbids executing programs from the app's data directory,
  which would make the thousands of executables in the rootfs unusable (the same trick Termux uses).
- **Termux:X11** (GPLv3) is display-only, connected over a standard X11 socket, with no code linkage.
- The **web desktop** needs no display companion at all: Xvnc, websockify and noVNC live inside the
  Debian image and are reached over HTTP + WebSocket.

## Three display modes

Chosen in the app under *Settings → Display*, effective on the next start (the host passes it to
tortix-init via `TORTIX_SESSION`, which overrides `/etc/tortix/tortix.conf` in the image):

| Mode | Requires | Usage |
|---|---|---|
| **On-device desktop** | Termux:X11 | The desktop renders on the phone/tablet screen; touch, keyboard and stylus are handled by Termux:X11 |
| **Web desktop** | nothing | The desktop runs on an Xvnc inside Linux (`:1`, localhost only) and is operated from a browser via the noVNC page; ideal for remote access, environments without an X server, or using the tablet's Linux from a computer |
| **Services only** | nothing | No desktop; services (sshd etc.) run in the background, managed with `tortixctl` |

The web desktop is at `http://127.0.0.1:6080/vnc.html` (append `?autoconnect=true&resize=remote` to
connect automatically; Xvnc and websockify listen on localhost
inside the userland, which shares the network namespace with Android — so the address is the same
on the device and on a computer). The served page is a touch-optimized client built for phones:
tap = left click, drag = press-and-drag, long press = right click, two fingers = scroll, and the
desktop reshapes itself when you rotate the screen (remote resize; with `resize=scale` the server
geometry stays fixed and is only scaled to fit). A keyboard button forwards typing to the remote
(no IME composition). The classic full noVNC UI remains at `/full/vnc.html`:

- **Browser on the device**: open the address directly, or tap *Open in browser* in the app.
- **Browser on a computer**: `adb forward tcp:6080 tcp:6080`, then open the same address.
- **Plain LAN**: set `[web] listen` to `"0.0.0.0"` in `/etc/tortix/tortix.conf` inside the image,
  set a password with `tigervncpasswd /etc/tortix/vnc.pass`, restart, and open
  `http://<device-ip>:6080/vnc.html`. Without a password file, do **not** listen on 0.0.0.0 —
  the desktop would be fully exposed.

`[web]` also accepts `geometry` (default 1280x800), `port` and `display`. `tortixctl status` shows
the built-in `xvnc` and `webvnc` services; logs land in `/var/log/tortix/xvnc.log` and
`webvnc.log`.

## Run it in an emulator on your computer (Mac)

The whole chain can be exercised without a real device, and the Debian desktop operated from the
computer's browser:

```sh
make apk images                                  # or use the existing dist/ artifacts
sdkmanager "emulator" "platform-tools" "system-images;android-34;google_apis;arm64-v8a"
scripts/emulator.sh --open                       # creates the AVD, boots the emulator, installs APK + image, opens the browser
```

What the script does: creates a `tortix` AVD (Pixel Tablet profile, 4 GB RAM, 16 GB data
partition) → boots the emulator and waits for it → disables the phantom-process limit as root →
installs the APK, grants storage permission, pushes the image → starts the app in web mode
(via `am start --es image_path … --es session web`, which imports the image automatically) →
`adb forward tcp:6080` → waits until the noVNC page answers 200 → opens the browser.
Subsequent runs only need `scripts/emulator.sh --no-install --open` (image already installed).

## Repository layout

| Path | Contents |
|---|---|
| `rootfs/` | Debian 13 arm64 image builds: `build.sh` → mmdebstrap inside Docker → chroot customization; `variants/` package lists for the three tiers, `overlay/` files copied over the image's `/etc` |
| `linux-userland/tortix-init/` | Userland init and service manager (Rust). The same binary doubles as `tortixctl`. `build.sh` compiles it inside a Debian 13 container and packs a deb |
| `runtime/proot/` | NDK build of the Termux proot fork: pinned version + SHA-256, talloc statically linked via a minimal shim |
| `android/` | Host app (Kotlin + Compose). `runtime/` startup args and process management, `install/` image install & download, `service/` foreground service |
| `packaging/` | deb metadata and man pages |
| `scripts/` | `smoke.sh`: unpacks an image in an arm64 container and actually runs tortix-init in a chroot; `emulator.sh`: boots app + web desktop in an Android emulator |
| `docs/` | Design and tech-stack documents |

## Prerequisites

- Apple Silicon Mac (arm64 containers run natively, no qemu)
- Docker Desktop (must be able to pull `debian:trixie`; a registry mirror helps in China)
- Android SDK: `platforms;android-36`, `build-tools`, `ndk;27.x` — default path `~/Android/Sdk`
- JDK 17: `make jdk` downloads it into `.tooling/` without touching the system Java
- A Rust toolchain (for running unit tests on the host)

## Build

```sh
make init      # tortix-init → dist/deb/tortix-init_0.1.0_arm64.deb
make proot     # proot + loader → android/app/src/main/jniLibs/arm64-v8a/
make images    # base / desktop / dev images → dist/*.tar.zst
make apk       # → android/app/build/outputs/apk/debug/app-debug.apk (runs JVM unit tests)
make test      # tortix-init unit tests (on the host)
make smoke     # verify the desktop image in a container: unpack, chroot, run tortix-init
make dist      # collect into dist/ and generate SHA256SUMS
```

`make rootfs VARIANT=base` builds a single tier; `MIRROR=https://mirrors.ustc.edu.cn/debian make
images` uses a regional mirror (`make init` accepts `MIRROR` too; deb.debian.org can be as slow as
100 KB/s from some networks).

Image tiers (sizes after unpacking):

| Tier | Contents | Packed | Unpacked |
|---|---|---|---|
| base | command-line Debian 13, git / ssh client / common tools | 83 MB | 376 MB |
| desktop | base + Xfce 4.20 + Fcitx5 Chinese input + Onboard touch keyboard + **Chromium (default browser)** + Firefox ESR (fallback) + Noto CJK fonts + web desktop (Xvnc / noVNC / websockify) | 790 MB | 2.1 GB |
| dev | desktop + gcc / clang / gdb / cmake / Python 3 / pip / venv / openssh-server + **Rust (rustup via rsproxy.cn)** | 1.0 GB | ≈ 3.2 GB |

## Installing on a device

1. Device requirements: arm64, Android 9+ (minSdk 28); 8 GB RAM and Android 11–16 recommended.
2. Install — the on-device desktop mode additionally needs a display companion; web desktop and
   services-only do not:
   - `dist/tortix-0.1.0.apk`
   - [Termux:X11](https://github.com/termux/termux-x11/releases/tag/nightly)
     `termux-x11-default-release.apk` (only for the on-device desktop mode)
3. Transfer an image to the device (e.g. `adb push dist/tortix-debian13-desktop-arm64-0.1.0.tar.zst
   /sdcard/Download/`) or enter a download URL in the app.
4. Open Tortix → *Choose image file* → wait for the unpack (≈ 2 GB, seconds to minutes) → it starts
   automatically.
5. On-device desktop: tap *Open desktop*. Web desktop: switch *Settings → Display* to *Web desktop*,
   start, tap *Open in browser* — or run `adb forward tcp:6080 tcp:6080` on a computer and open
   `http://127.0.0.1:6080/vnc.html`.
6. **Input for programming (recommended order)**:
   - **SSH terminal (preferred — identical-to-local typing)**: the dev image starts sshd at boot on
     port **2222** (port 22 needs a kernel privilege the app does not have). With a key set up:
     `adb forward tcp:2222 tcp:2222 && ssh -p 2222 root@127.0.0.1`; on the same LAN just
     `ssh -p 2222 root@<device-ip>`. Keys: append your public key to `~/.ssh/authorized_keys` inside
     the userland (can be written directly with `adb shell`; mind the ownership must match the app's
     uid), or run `passwd` in the desktop terminal and log in with a password. **VS Code
     Remote-SSH** works as-is: the login shell has rustc / cargo / git ready and `CARGO_TARGET_DIR`
     is already applied.
   - **Browser web desktop**: fine for daily use. Chinese input is best done with Fcitx5 inside the
     desktop (toggle with Ctrl+Space and type pinyin — word composition happens on the Linux side),
     or simply work over SSH where the computer's IME works perfectly.
   - **On-device desktop (Termux:X11 + hardware keyboard)**: pending verification on real devices.
7. Optional: enable *Start at boot* in the app and select Tortix as the default home screen in
   system settings to boot straight into Linux.
8. Phantom-process limit (Android 12+ caps an app's child processes — 32 system-wide by default):
   **verified that Tortix's foreground service protects the processes from being killed — normally
   no action is needed**; on some vendor ROMs, if a startup still fails, run once via adb
   ```sh
   adb shell device_config set_sync_disabled_for_tests persistent
   adb shell device_config put activity_manager max_phantom_process_count 2147483647
   adb shell settings put global settings_enable_monitor_phantom_procs false
   ```

Inside the desktop: `tortixctl status` for services, `tortixctl start sshd` for SSH (dev image),
`/etc/tortix/rc.local` for boot scripts, `/etc/tortix/services.d/*.toml` to define services.
`man tortix-init` has the full story.

### Browser (for developers)

The default browser is **Chromium** — the same Blink engine as Microsoft Edge: identical Chrome Web
Store and DevTools. Why not Edge itself: **Microsoft ships no official arm64 Linux build of Edge**
— the official apt repo's Release file declares arm64, but only amd64 packages exist (verified
against `packages.microsoft.com/repos/edge`). Firefox ESR stays as a fallback. Baked-in
configuration:

- `--no-sandbox --no-first-run` injected via Debian's official `/etc/chromium.d/tortix-proot.sh`
  mechanism — Chromium's sandbox relies on user namespaces, which do not exist under proot, so the
  browser will not start without them
- Chromium set as the system default browser (update-alternatives + `/etc/xdg/mimeapps.list`)
- Version pinned at build time (currently 156.0.8078.159); `apt upgrade` on the device follows upstream

**About NPU acceleration (honest answer)**: not possible on the browser side today — Edge's NPU
features (Copilot, Studio Effects) are Windows-only; Chromium's WebNN has CPU-only backends on
Linux; the phone's NPU (QNN / NNAPI) can only be driven from Android-side processes, which a browser
process cannot reach. The planned **Gateway AI bridge** (M2) will let Linux-side apps reach the NPU
through Android and expose it to web/apps as a local API (e.g. an OpenAI-compatible llama.cpp
service); for rendering itself, the current ceiling is llvmpipe software rendering (Turnip/Zink for
Adreno devices is a later milestone).

### Rust (built into the dev image)

The dev image installs rustup following the tutorial at [rsproxy.cn](https://rsproxy.cn),
system-wide to fit the single-user layout: toolchains under `/usr/local/rustup` +
`/usr/local/cargo`, proxies in `/usr/local/bin` (`rustup` / `rustc` / `cargo`). The mirror is baked
into the environment (`RUSTUP_DIST_SERVER` / `RUSTUP_UPDATE_ROOT` in `/etc/profile.d/00-rust.sh`
and tortix's `[env]`), and `$CARGO_HOME/config.toml` carries the tutorial's `rsproxy-sparse` crates
source:

```sh
rustc --version && cargo --version   # stable pinned at build time; hello-world builds and serde fetches verified in the build container
rustup update                        # follow the latest stable on-device, still via rsproxy
cargo add serde && cargo build       # crates.io through rsproxy-sparse
```

Build artifacts are unified: `CARGO_TARGET_DIR=/usr/local/cargo/target` is baked into the image
environment (profile.d and tortix `[env]`), so every project builds onto the app's private data
partition (fast) and projects on `/sdcard` never grow a `target/` of their own. To opt out for one
project, add `build.target-dir` in a project-level `.cargo/config.toml`.

All of the above was verified on the emulator: `CARGO_TARGET_DIR` applies in login shells, a hello
world builds offline with no `target/` in the project, `serde_json` fetches and builds through
rsproxy in 6 seconds total, and binaries land in `/usr/local/cargo/target/debug/`.

## Verified / not verified

**Verified locally:**

- tortix-init: 26 unit tests (config parsing, `TORTIX_SESSION` override, dependency ordering,
  backoff restarts, control socket, graceful stop, the X-wait wrapper and port derivation of both
  desktop session kinds); process-level end-to-end run on macOS; compiled with Debian's own rustc
  inside a Debian 13 arm64 container and packed into a deb (the Linux-only `prctl` code compiles
  only in that build).
- Image tiers: built successfully; `make smoke` passes for the desktop image — unpacked in a
  container, chrooted, tortix-init performs a real headless boot (services, autostart scripts,
  `tortixctl ping/status/restart/shutdown`, clean exit), then boots once in **web mode**: Xvnc `:1`
  and websockify listen on localhost only, `GET /vnc.html` returns 200, xfce4-panel / xfwm4 /
  xfdesktop all live on `:1`, the VNC handshake (`RFB 003.008`) succeeds, `tortixctl
  status/shutdown` behave, exit code 0.
- proot: compiles with NDK 27, depends only on `libc.so` / `libdl.so`; the loader is a static ELF.
- App: `assembleDebug` passes; 10 JVM unit tests pass (proot argv and `-v` value, environment,
  locale / hostname / DNS / DPI derivation).
- **Full chain on an Android 14 emulator** (AVD with the Pixel Tablet profile, API 34 google_apis
  arm64, SELinux enforcing, app in the `untrusted_app_27` domain): one run of `scripts/emulator.sh`
  installs the APK → pushes the image → imports it in-app (copy + SHA-256 + unpack 1.7 GB in ~15 s)
  → starts in web mode automatically → `adb forward` → noVNC answers 200, in about 20 seconds;
  the full Xfce desktop appears in the Mac browser, with mouse clicks, keyboard input, Thunar and
  terminal all working, including `cat /etc/tortix-release; uname -a; tortixctl status` (the kernel
  reports `6.1.23-android14`); *Stop* in the app → `tortixctl shutdown` → the whole D-Bus / Xfce /
  Xvnc process tree exits cleanly within one second.
- Five real-device-class issues were caught and fixed on the emulator: SELinux denies hard links to
  apps (Android 11+, `avc: denied { link }` — the installer copies instead); the Termux proot fork
  wants `-v <integer>`; `dbus-launch` kills the D-Bus session when the X server is not yet
  answering (sessions now wait for a successful `xdpyinfo` handshake — 3/3 cold-cache starts
  passed, vs 2/3 with the old logic); the app-side `LocalSocket` never actually connected (abstract
  namespace default + `setSoTimeout` before `connect`), so Stop used to fall back to a hard kill;
  and hard-killing proot leaves orphans — now graceful shutdown comes first, a timeout falls back
  to killing the /proc process tree, tortix-init and its services set `PR_SET_PDEATHSIG`, and
  leftovers are swept before the next start.

**Not yet verified on real devices** (what an emulator cannot replace — the next step):

- The on-device desktop path end-to-end: `app_process` launching Termux:X11 and completing the
  handshake, the X11 socket being visible to proot through the shared `/tmp`, touch / keyboard /
  DPI. Termux:X11 is not installed on the emulator; only the web desktop was exercised.
- Android versions and vendor ROMs: how targetSdk-28 exec of rootfs binaries behaves on Android
  9–16 hardware (confirmed viable on an Android 14 emulator); real-world background throttling and
  phantom-process limits (disabled via adb on the emulator).
- zstd-jni unpack time and memory peak for the 2 GB image on real hardware; web-desktop latency on
  real device browsers and LAN.
- Audio (Android-side PulseAudio not implemented yet).

## Known limitations

- No systemd, no FUSE, no privileges: snap / flatpak / docker / sshfs are unavailable; the browser
  needs `--no-sandbox`.
- The whole userland runs as one fake-root identity (proot `--root-id`); root's home is
  `/home/tortix`.
- Android 11+ SELinux forbids hard links by untrusted apps: the installer unpacks outside proot, so
  the image's hard links (`perl5.40.1`, `perlthanks`, `zipinfo` — three of them) are copied into
  regular files. Inside the userland this is not an issue — proot's `--link2symlink` emulates
  `link()` with symlinks and apt/dpkg work normally.
- The image keeps the 8 device nodes mmdebstrap created; the installer skips them (apps may not
  create device nodes) and Android's `/dev` is bound at runtime.
- GPU acceleration is not configured — llvmpipe software rendering by default; the web desktop is
  Xvnc software rendering + VNC encoding, fine for remote work but not as smooth as the on-device
  desktop.
- arm64 only.

## License

This project's own code is released under [GNU AGPL-3.0](LICENSE) (see `LICENSE` in the root). Beyond the usual copyleft terms, AGPL's network-service clause means that anyone who modifies Tortix and offers it as a network service must also make the modified source available to that service's users.
Licenses and source-availability for bundled and installed third-party components are described in
[`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md) and section 8 of
[`docs/TECH_STACK.md`](docs/TECH_STACK.md): proot (GPL-2.0) ships as a standalone process inside
the APK with source availability noted; Termux:X11 (GPL-3.0) is a companion app installed separately
by the user, with no code linkage; components inside the rootfs are standard Debian packages under
their own licenses.
