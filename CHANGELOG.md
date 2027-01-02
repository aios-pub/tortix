# Changelog

All notable changes to this project are documented here.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/);
versions are semver-ish (pre-1.0: breaking changes bump the minor version).

## [0.1.20] - 2027-01-02

### Fixed

- **"App 内显示" finally renders the desktop.** Every release since 0.1.4 sent
  the same malformed SetPixelFormat message: the red/green/blue shift fields are
  one byte each followed by 3 padding bytes (RFC 6143 §7.5.1; TigerVNC reads
  them with `readU8`), but the client wrote them as 2-byte shorts. The server
  decoded overlapping colour channels and dropped every connection with
  "Invalid pixel format" — the EOF the app then showed. The 0.1.19 diagnosis
  ("TigerVNC rejects 16bpp") was wrong; the field width was the bug all along.
- **The picture keeps updating.** Two defects hiding behind the connect failure
  would have frozen the desktop after its first frame: the client never sent the
  follow-up FramebufferUpdateRequest (RFB answers one update per request), and
  the viewer handed Compose the same Bitmap instance every frame, so nothing
  invalidated the draw.
- **Touch and keyboard input reach the desktop.** Pointer and key events were
  written to the socket from the main thread — where Android forbids network
  I/O — and the resulting NetworkOnMainThreadException was swallowed, so every
  tap, drag and keystroke had been silently dropped since the viewer's first
  release. Input is now queued and sent from a background thread.
- Touch fixes in the viewer: a long press with a perfectly still finger now
  registers (it needed pointer motion before), the right button is released when
  the finger lifts, a plain tap is a click, and two-finger scrolling follows the
  natural direction (the content moves with the fingers).
- Clipboard changes on the Linux side no longer end the session: ServerCutText
  is message type 3 (6 is the client-to-server direction).
- Loopback connections use `Proxy.NO_PROXY`: the default `Socket()` is
  proxy-aware, and with a system proxy or tunnel present a connect to ::1 can
  "succeed" without the server ever seeing it.
- The viewer's own buttons (返回 / 键盘 / 重试) were dark text on the dark bar —
  unreadable black boxes; they use explicit light colours now.
- **The soft keyboard's backspace key never did anything.** The keyboard field
  was emptied after every keystroke, so the key had nothing to delete and no
  event was ever sent. The field now keeps what was typed and forwards the
  difference (deletions become Backspace, new text becomes characters).
- The keyboard's Enter key (✓) is a Return on the desktop; before it only
  closed the keyboard or did nothing.
- **Gboard no longer rewrites what you type.** Despite the no-suggestions flag
  it "corrected" commands on commit (`la` became `ls`); the field now uses the
  password input type — unmasked, with autofill off — which keyboards leave
  alone.
- Pressing Enter on a hardware keyboard with nothing focused **exited the
  viewer**: Compose focused the first button ("返回") on the first key press and
  Enter clicked it. Keyboard focus belongs to the desktop now.
- The "retrying" notice no longer stays burned over the desktop once connected.
- The system back gesture/button returns to the settings instead of leaving
  the app.

### Changed

- The in-app desktop renders **in landscape with the system bars hidden** (swipe
  to peek) — a 16:10 desktop in a portrait phone was a letterboxed strip — and
  the previous orientation is restored on exit. The activity handles rotation
  itself, so turning the phone no longer recreates it and reconnects the viewer.
- The desktop is sized to "display minus the viewer bar", so it lands pixel for
  pixel in the area above it instead of being scaled down and letterboxed.
- The viewer's bottom bar is always exactly that tall — with the keyboard row
  too (its field is a compact pill instead of a 56dp Material field) — and
  floats above the soft keyboard; the desktop keeps its full size while typing.
  The display-mode chips on the main screen no longer wrap long English labels
  ("Services only").

### Added

- The RFB protocol now lives in a pure-JVM `RfbClient` covered by a
  scripted-server unit test that decodes the client's bytes exactly like
  TigerVNC (`PixelFormat::read` + `isSane`, ported verbatim) and runs the full
  handshake, the update loop and the failure paths — the test every earlier
  release was missing.
- **Hardware and Bluetooth keyboards type into the desktop.** Tap the desktop
  once and every key goes to X as a key event: letters and symbols by character
  (no matching keyboard layout needed), Shift/Ctrl/Alt/Super from the key
  events' meta state (Ctrl+C interrupts, Tab completes, Shift+click extends a
  selection), arrows, Home/End/Page keys, F1–F12, Delete, Insert, and key
  repeats. The mapping is a small table with its own unit test.

## [0.1.19] - 2027-01-02

### Fixed

- **The server rejected the viewer's pixel format** ("Invalid pixel format" in
  the xvnc log, EOF in the app): TigerVNC only accepts depth-24 formats, and the
  viewer asked for 16bpp RGB565. The viewer now requests 32bpp/depth-24 with
  shifts that land the raw bytes exactly in Android's ARGB_8888 row layout
  (alpha zero, bitmap marked opaque), so updates copy straight into the bitmap.

## [0.1.18] - 2027-01-02

### Fixed

- **dev-image builds no longer depend on rsproxy.cn reachability.** The dev
  variant is the only one installing Rust, and its bootstrap URL was wrong for
  the official mirror: `static.rust-lang.org/rustup-init.sh` is a permanent 404
  (the official entry point is `sh.rustup.rs`), so CI builds only succeeded
  when the China-mirror fallback happened to be reachable. The mirror chain now
  uses the correct bootstrap URL per mirror.

## [0.1.17] - 2027-01-02

### Fixed

- **Web client: rotating on the user's first tap felt like broken touch** — the
  auto-landscape feature entered fullscreen and turned the page 90° under the
  finger, so that tap landed somewhere else. The first tap is no longer
  hijacked; the ↻ button pulses instead, and tapping it (deliberately) locks
  landscape. Unfinished gestures are also dropped when the viewport rotates,
  so releases never click a rotated spot.

## [0.1.16] - 2027-01-02

### Fixed

- **The viewer crashed right after connecting** with BufferOverflowException:
  the SetPixelFormat message carried 3 extra bytes (23 instead of 20), which
  overflowed the message buffer and desynced the RFB protocol. Field logs
  showed the handshake completing and the app closing — the last blocker
  before the desktop renders in-app.

## [0.1.15] - 2027-01-02

### Fixed

- **The in-app viewer now reaches Xvnc on IPv6 loopback too.** On this device
  TigerVNC's `-localhost` bound ::1 only, so every IPv4 connect to
  127.0.0.1:5901 was refused while the browser (via websockify on IPv4) worked
  fine — the exact split seen in the field. The client tries 127.0.0.1 and ::1
  in turn and remembers the working one.

## [0.1.14] - 2027-01-02

### Fixed

- **The viewer no longer gives up during a cold boot.** A refused connect fails
  instantly, so the old 20-attempt cap ran out in ~30 seconds — before Xvnc
  finished booting (proot + dbus + desktop can take a minute). The retry window
  is now ~15 minutes; on-device logs confirmed Xvnc was listening all along
  while the viewer had already stopped trying.
- The "image contains no Xvnc" diagnostics false alarm: Debian ships Xvnc
  behind links the plain file probe misses; the base-variant warning now only
  appears when there is neither a binary nor a service log.

## [0.1.13] - 2027-01-02

### Fixed

- Tapping 日志 now scrolls the log card into view — it sits below the settings
  card, so the tap previously looked like a dead button.

## [0.1.12] - 2027-01-02

### Added

- The mobile web client gained a **landscape lock** (the ↻ button): fullscreen +
  pinned landscape orientation, with the desktop reshaping itself accordingly.
  Links opened by the app carry `orient=landscape`, which arms the lock on the
  first tap of the page (browsers require a user gesture).

### Fixed

- In-app buttons no longer wrap long Chinese labels mid-word ("在浏览器中打 开"):
  tighter, single-line action buttons across the main screen.

## [0.1.11] - 2027-01-02

### Improved

- The viewer's automatic diagnostics now appear from the second failed connect
  instead of only after the final give-up, and the per-attempt connect timeout
  is shortened (loopback) so the retry cycle is faster.

## [0.1.10] - 2027-01-02

### Fixed

- The last leftover Termux:X11 copy: selecting "App 内显示" showed the old
  desktop-mode description ("install Termux:X11 first") because the description
  switch fell into a legacy `else` branch. It now shows the in-app description
  (also for a legacy stored mode value).
- Removed the inert "启动后打开桌面" switch — every selectable mode opens the
  desktop by itself.

## [0.1.9] - 2027-01-02

### Changed

- **Removed every third-party-app guide from the home screen** — the phantom-process
  fix card (Shizuku / Termux / adb commands) is gone; Tortix now relies solely on
  its own foreground service to keep the desktop processes alive.

### Fixed

- The viewer failure screen now shows **automatic diagnostics**: whether the
  imported image contains Xvnc at all (base variant = no desktop), and the last
  lines of the xvnc service log, so the actual cause is visible in the app.
- Fixed two overlapping status texts on the connecting screen.

## [0.1.8] - 2027-01-01

### Fixed

- The in-app viewer no longer dies on the first failed connect. Xvnc comes up
  after the other web services, so the first connect could land before the
  server listened (ECONNREFUSED) and the screen stayed dead forever. The viewer
  now retries for ~40s, and on final failure shows a manual retry button plus
  an actionable hint (check the xvnc service in the log, the Android 12+
  phantom-process fix, or the image variant).

## [0.1.7] - 2027-01-01

### Fixed

- **"App 内显示" now actually shows the desktop in-app** — the built-in VNC viewer
  (VncScreen) existed since 0.1.4 but was never wired into the UI, so selecting the
  mode ran the session with nothing on screen. The viewer now takes over the screen
  while running; its back button returns to the app without stopping Linux. Also
  fixed the viewer's touch coordinate mapping (the view size was never captured,
  which broke drag and right-click).
- The Web address of the same desktop is now shown with a copy button while running
  in both "App 内显示" and "Web 桌面" modes, so the browser client stays reachable.

## [0.1.6] - 2027-01-01

### Changed

- **Touch-friendly web desktop with rotation support** — tortix-init now writes a
  mobile-optimized client page (`<run_dir>/novnc-web`, served by websockify at
  `/vnc.html` instead of the stock page): tap = left click, drag = press-and-drag,
  long press = right click (with haptic feedback), two fingers = scroll, a keyboard
  button for typing, and the desktop automatically reshapes on window/rotation
  changes (RFB remote resize, scale-to-fit as fallback). The stock full noVNC UI
  stays available at `/full/vnc.html`; `resize=scale` keeps the old fixed-geometry
  behavior. When the custom page cannot be written, websockify falls back to the
  packaged noVNC page.

## [0.1.5] - 2027-01-01

### Changed

- Removed the on-device desktop mode (Termux:X11) from the UI — Tortix is now a
  single-app solution: install the APK, import an image, and the desktop renders
  in-app. Web desktop and Termux:X11 remain available for power users who prefer
  them, but the default flow requires nothing external.

## [0.1.4] - 2027-01-01

### Added

- In-app VNC desktop viewer — the desktop renders inside the app itself with a
  single APK, no companion apps needed.
- CI: rustup mirror fallback chain (fetch mirror → rsproxy → official) so
  toolchain downloads survive flaky mirrors.

## [0.1.3] - 2027-01-01

### Added

- **One-tap phantom-process fix via Shizuku** — install the Shizuku app, pair
  inside its UI (Android 11+, no computer, no command line), start it via
  Wireless debugging, then tap the fix button in Tortix. No Termux needed.
- New launcher icon: a geometric tortoise carrying its home (adaptive icon with
  Android 13+ themed/monochrome support).

## [0.1.2] - 2027-01-01

### Added

- In-app guide + copyable commands for fixing the Android 12+ phantom-process
  limit **without a computer** (on-phone wireless debugging via Termux).

## [0.1.1] - 2027-01-01

### Changed

- **Web desktop is now the default display mode** — a fresh install works out of
  the box with only the APK + an image; no companion app needed. Switch to the
  on-device desktop in Settings once Termux:X11 is installed.
- Startup no longer fails when the on-device desktop is selected but Termux:X11
  is missing: it falls back to the web desktop automatically for that start.

### Added

- One-tap Termux:X11 installer inside the app (fetches the arm64 nightly APK
  from upstream and hands it to the system installer).
- Startup failures now auto-expand the log card, and on Android 12+ the
  phantom-process hint is shown inline.

## [0.1.0] - 2026-12-31

First public build. Everything below is included in this release.

### Added

- **Runtime**: proot (Termux fork) built for Android arm64 with the NDK,
  statically linked against a minimal talloc shim; shipped as `libproot.so`
  inside the APK (`runtime/proot/`).
- **Userland init**: tortix-init (Rust) — TOML service definitions
  (`/etc/tortix/services.d/*.toml`), backoff restarts, Unix-socket control
  protocol with the `tortixctl` client, `PR_SET_PDEATHSIG` so no orphans are
  left behind, autostart scripts (`rc.local` equivalents)
  (`linux-userland/tortix-init/`).
- **Session modes** selectable from the host app and passed via
  `TORTIX_SESSION`:
  - `desktop` — Xfce on the Android-side X server (Termux:X11);
  - `web` — Xfce on an in-image Xvnc (`:1`) served to browsers through
    websockify/noVNC on `127.0.0.1:6080`; LAN exposure optional via
    `tigervncpasswd` + `[web] listen = "0.0.0.0"`;
  - `shell` / `none` — services only.
- **Rootfs pipeline**: reproducible Debian 13 arm64 images via mmdebstrap in a
  native-arm64 container; three variants (base / desktop / dev); chroot
  customization (locales, tz, first-boot files, Chromium defaults, rustup via
  rsproxy.cn, `CARGO_TARGET_DIR` unification) (`rootfs/`).
- **Host app** (Kotlin + Compose): image download / import (tar.zst, SHA-256
  verified, hard-link-safe extractor), foreground service with graceful
  shutdown and orphan cleanup, three display modes, Web-desktop URL entry,
  `am start --es image_path/--es session` scripting
  (`android/app/src/main/...`).
- **Tooling**: `scripts/smoke.sh` (container smoke test: headless boot, web
  desktop end-to-end, Rust checks), `scripts/emulator.sh` (one-command
  emulator run), Makefile entry points.
- **CI**: basic GitHub Actions pipeline (Rust unit tests + Android unit tests).

### Changed

- Renamed the project from its internal codename `alinux` to **tortix** ("a tortoise carrying
  its own home — Linux living inside Android, no root"). Everything follows the new name:
  binaries `tortix-init` / `tortixctl`, config `/etc/tortix/tortix.conf`, service dir
  `/etc/tortix/services.d/`, env `TORTIX_SESSION` / `TORTIX_CONF` / `TORTIX_RUN_DIR` /
  `TORTIX_LOG`, release file `/etc/tortix-release`, image names `tortix-debian13-*.tar.zst`, and the Android
  application id `dev.tortix.app`.

### Changed — license

- Relicensed the project from Apache-2.0 to **GNU AGPL-3.0** (decision of the sole
  copyright holder; applies from this commit onward). The already-published v0.1.0
  tag and its artifacts remain Apache-2.0 as originally distributed. Practical
  effect: anyone who modifies Tortix and offers it as a network service must make
  the modified source available to that service's users.

### Fixed (found during on-emulator bring-up, Android 14, SELinux enforcing)

- Android 11+ denies hard links to untrusted apps: installer copies instead of
  linking.
- Termux proot expects `-v <integer>`, not repeated `-v`.
- `dbus-launch` kills the session bus when the X server is not yet answering:
  sessions now wait for a real X handshake (`xdpyinfo`) before starting.
- Host-app control socket never connected (abstract namespace default +
  `setSoTimeout` before `connect`); now `Namespace.FILESYSTEM` and correct
  ordering.
- Orphaned userland processes after a killed app: per-process-tree cleanup on
  start/stop plus `PR_SET_PDEATHSIG` inside the userland.
