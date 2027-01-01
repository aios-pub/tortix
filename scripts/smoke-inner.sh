#!/bin/bash
# Runs inside the extracted image (chroot). Invoked by scripts/smoke.sh.
set -euo pipefail

echo "== system =="
. /etc/os-release
echo "$PRETTY_NAME"
cat /etc/tortix-release
echo "packages: $(dpkg -l | grep -c '^ii')"

echo "== tortix-init check =="
tortix-init check

echo "== headless boot: service + autostart + control socket =="
rm -rf /tmp/smoke && mkdir -p /tmp/smoke/svc /tmp/smoke/home /tmp/smoke/log
cat > /tmp/smoke/tortix.conf <<'EOF'
[session]
kind = "none"
[paths]
services = ["/tmp/smoke/svc"]
log_dir = "/tmp/smoke/log"
run_dir = "/tmp/smoke/run"
home = "/tmp/smoke/home"
autostart = ["/tmp/smoke/rc.local"]
[env]
SMOKE_MARKER = "from-config"
EOF
printf 'name = "ticker"\nshell = "i=0; while [ $i -lt 1000 ]; do echo tick $i; i=$((i+1)); sleep 0.2; done"\n' > /tmp/smoke/svc/ticker.toml
printf 'echo "autostart ran: HOME=$HOME SMOKE_MARKER=$SMOKE_MARKER"\n' > /tmp/smoke/rc.local
TORTIX_CONF=/tmp/smoke/tortix.conf tortix-init 2>/tmp/smoke/init.log &
INIT_PID=$!
sleep 2
export TORTIX_RUN_DIR=/tmp/smoke/run
tortixctl ping
tortixctl status
tortixctl restart ticker
sleep 1
tortixctl status
tortixctl shutdown
wait "$INIT_PID"
echo "tortix-init exit code: $?"
grep -q "started ticker" /tmp/smoke/init.log
grep -q "autostart ran: HOME=/tmp/smoke/home SMOKE_MARKER=from-config" /tmp/smoke/log/autostart.log
test -s /tmp/smoke/log/ticker.log
test ! -e /tmp/smoke/run/init.sock
echo "control socket, service log and autostart: ok"

echo "== time zone, locale, user =="
readlink /etc/localtime
locale -a | grep -E '^(zh_CN|en_US)\.utf8$'
grep '^root:' /etc/passwd
test -d /home/tortix/.config/tortix

echo "== desktop components =="
if [ -x /usr/bin/startxfce4 ]; then
  for b in startxfce4 xfce4-session xfwm4 xfce4-panel xfce4-terminal thunar fcitx5 fcitx5-configtool firefox-esr onboard pavucontrol pactl dbus-launch xrdb xrandr glxinfo; do
    printf '   %-18s %s\n' "$b" "$(command -v "$b" || echo MISSING)"
    command -v "$b" >/dev/null
  done
  # Version queries without a display: xfce4-session itself refuses to start here.
  dpkg-query -W -f='   ${Package} ${Version}\n' xfce4-session firefox-esr fcitx5
  echo "   zh fonts: $(fc-list :lang=zh | wc -l | tr -d ' ')"
  test "$(fc-list :lang=zh | wc -l)" -gt 0
  test -d /usr/share/X11/xkb
else
  echo "   (no desktop in this image)"
fi

echo "== web desktop: Xvnc + Xfce session + noVNC =="
if [ -x /usr/bin/Xvnc ] && [ -x /usr/bin/websockify ]; then
  for f in /usr/bin/tigervncpasswd /usr/share/novnc/vnc.html /usr/share/novnc/core/rfb.js; do
    test -e "$f" || { echo "missing $f"; exit 1; }
  done
  echo "novnc: $(dpkg-query -W -f='   ${Package} ${Version}\n' novnc websockify tigervnc-standalone-server | tr '\n' ' ')"
  rm -rf /tmp/.X11-unix && mkdir -p /tmp/.X11-unix
  # The shipped /etc/tortix/tortix.conf says "desktop"; the host's TORTIX_SESSION=web wins.
  TORTIX_CONF=/etc/tortix/tortix.conf TORTIX_SESSION=web tortix-init >/tmp/smoke/web.out 2>&1 &
  WEB_PID=$!
  ok=0
  for i in $(seq 1 75); do
    if curl -fsS -o /dev/null http://127.0.0.1:6080/vnc.html 2>/dev/null; then ok=1; break; fi
    sleep 0.4
  done
  test "$ok" = 1 || { echo "noVNC page did not come up"; cat /tmp/smoke/web.out; exit 1; }
  echo "GET /vnc.html -> $(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:6080/vnc.html)"
  test -S /tmp/.X11-unix/X1
  echo "Xvnc is reachable only on localhost: $(ss -ltn 2>/dev/null | grep -E ':5901|:6080' | tr -s ' ' | tr '\n' ';')"
  # The Xfce session must be up on :1 (panel, window manager, settings daemon).
  ok=0
  for i in $(seq 1 50); do
    if pgrep -x xfce4-panel >/dev/null && pgrep -x xfwm4 >/dev/null && pgrep -x xfsettingsd >/dev/null; then ok=1; break; fi
    sleep 0.4
  done
  test "$ok" = 1 || { echo "Xfce session did not come up"; tail -30 /tmp/smoke/web.out; tail -20 /var/log/tortix/session.log; exit 1; }
  DISPLAY=:1 xwininfo -root -children 2>/dev/null | grep -ioE '"(xfce4-panel|xfwm4|xfdesktop|xfce4-settings)' | sort -u | tr '\n' ' '; echo
  DISPLAY=:1 xdpyinfo | grep -E 'dimensions'
  # This boot reads /etc/tortix/tortix.conf, so the socket is in the default run dir.
  TORTIX_RUN_DIR=/run/tortix tortixctl status
  # A VNC handshake proves the websocket target is the X server's.
  python3 - <<'PY'
import socket
s = socket.create_connection(("127.0.0.1", 5901), timeout=5)
print("Xvnc banner:", s.recv(12))
s.close()
PY
  TORTIX_RUN_DIR=/run/tortix tortixctl shutdown
  wait "$WEB_PID"
  echo "tortix-init (web) exit code: $?"
  grep -E 'web desktop|started xvnc|started webvnc' /tmp/smoke/web.out
  echo "--- xvnc.log ---"; tail -3 /var/log/tortix/xvnc.log
else
  echo "   (no web desktop in this image)"
fi

echo "== apt sources =="
grep -c '^URIs:' /etc/apt/sources.list.d/debian.sources

echo "== developer browser (chromium) =="
if [ -x /usr/bin/chromium ]; then
  timeout 30 /usr/bin/chromium --no-sandbox --version
  test -f /etc/chromium.d/tortix-proot.sh && grep -q "no-sandbox" /etc/chromium.d/tortix-proot.sh && echo "proot flags: ok"
  grep -q "x-scheme-handler/http=chromium.desktop" /etc/xdg/mimeapps.list && echo "default browser: chromium ok"
else
  echo "   (no chromium in this image)"
fi

echo "== rust (dev image, rsproxy.cn) =="
if [ -x /usr/local/bin/cargo ]; then
  export RUSTUP_HOME=/usr/local/rustup CARGO_HOME=/usr/local/cargo
  export RUSTUP_DIST_SERVER="https://rsproxy.cn" RUSTUP_UPDATE_ROOT="https://rsproxy.cn/rustup"
  rustc --version
  cargo --version
  grep -q 'rsproxy-sparse' "$CARGO_HOME/config.toml" && echo "crates mirror: rsproxy-sparse ok"
  # CARGO_TARGET_DIR must come from the environment (profile.d / tortix [env]), not
  # from this script: build hello world and check where the artifacts land.
  unset CARGO_TARGET_DIR
  [ -f /etc/profile.d/00-rust.sh ] && . /etc/profile.d/00-rust.sh
  grep -q 'CARGO_TARGET_DIR' /etc/tortix/tortix.conf && echo "target dir env: $(cargo new /tmp/smoke-hello --bin --vcs none >/dev/null; cd /tmp/smoke-hello; cargo build --offline -q; test -x /usr/local/cargo/target/debug/smoke-hello && test ! -e target && echo redirected ok)"
  rm -rf /tmp/smoke-hello
else
  echo "   (no rust in this image)"
fi

echo "SMOKE OK"
