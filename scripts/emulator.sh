#!/bin/bash
# Runs the tortix app in an Android emulator on this Mac and brings the Debian
# desktop up in "web" mode, reachable from a browser on the Mac through adb.
#
#   scripts/emulator.sh [--open] [--session web|desktop|none] [--image FILE] [--no-install]
#
# Requires: Android SDK (emulator, platform-tools, avdmanager) and a built APK
# (`make apk`). The first run downloads nothing; the system image must be
# installed once with
#   sdkmanager "platform-tools" "emulator" "system-images;android-34;google_apis;arm64-v8a"
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
EMULATOR="$SDK/emulator/emulator"
ADB="$SDK/platform-tools/adb"
AVD="${TORTIX_AVD:-tortix}"
SYSTEM_IMAGE="system-images;android-34;google_apis;arm64-v8a"
WEB_PORT=6080

OPEN=0 SESSION=web IMAGE="" INSTALL=1
while [ $# -gt 0 ]; do
  case "$1" in
    --open) OPEN=1 ;;
    --session) SESSION="$2"; shift ;;
    --image) IMAGE="$2"; shift ;;
    --no-install) INSTALL=0 ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done
IMAGE="${IMAGE:-$(ls -t "$ROOT"/dist/tortix-debian13-desktop-arm64-*.tar.zst 2>/dev/null | head -1 || true)}"
APK="${APK:-$(ls -t "$ROOT"/android/app/build/outputs/apk/debug/app-debug.apk 2>/dev/null | head -1 || true)}"

# --- AVD ------------------------------------------------------------------------
if [ ! -d "$HOME/.android/avd/$AVD.avd" ]; then
  echo "creating AVD $AVD ($SYSTEM_IMAGE)"
  echo no | "$SDK/cmdline-tools/latest/bin/avdmanager" create avd -n "$AVD" -k "$SYSTEM_IMAGE" -d pixel_tablet >/dev/null
  CFG="$HOME/.android/avd/$AVD.avd/config.ini"
  sed -i.bak -e 's/^hw.ramSize=.*/hw.ramSize=4096/' -e 's/^disk.dataPartition.size=.*/disk.dataPartition.size=16G/' "$CFG" && rm -f "$CFG.bak"
fi

# --- emulator -------------------------------------------------------------------
if ! "$ADB" devices | grep -q '^emulator-'; then
  echo "starting emulator $AVD"
  nohup "$EMULATOR" -avd "$AVD" -no-boot-anim -netdelay none -netspeed full >/tmp/tortix-emulator.log 2>&1 &
  disown
fi
"$ADB" wait-for-device
for i in $(seq 1 120); do
  [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ] && break
  sleep 2
done
"$ADB" shell getprop sys.boot_completed | grep -q 1 || { echo "emulator did not boot; see /tmp/tortix-emulator.log" >&2; exit 1; }
echo "emulator up: Android $("$ADB" shell getprop ro.build.version.release | tr -d '\r'), $("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')"

# Android 12+ caps the number of child processes of an app (32 by default), far too
# few for a desktop. Needs a debuggable build (adb root), like every emulator image.
"$ADB" root >/dev/null 2>&1 || true
"$ADB" wait-for-device
"$ADB" shell 'device_config set_sync_disabled_for_tests persistent
device_config put activity_manager max_phantom_process_count 2147483647
settings put global settings_enable_monitor_phantom_procs false' >/dev/null

# --- app and image --------------------------------------------------------------
if [ "$INSTALL" = 1 ]; then
  [ -f "$APK" ] || { echo "APK not found: $APK (run make apk)" >&2; exit 1; }
  echo "installing $(basename "$APK")"
  "$ADB" install -r -g "$APK" >/dev/null
  "$ADB" shell pm grant dev.tortix.app android.permission.READ_EXTERNAL_STORAGE
  "$ADB" shell pm grant dev.tortix.app android.permission.WRITE_EXTERNAL_STORAGE
  if [ -n "$IMAGE" ] && [ -f "$IMAGE" ]; then
    echo "pushing $(basename "$IMAGE")"
    "$ADB" shell mkdir -p /sdcard/Download
    "$ADB" push "$IMAGE" /sdcard/Download/ >/dev/null
    IMAGE_PATH="/sdcard/Download/$(basename "$IMAGE")"
  else
    IMAGE_PATH=""
  fi
  # Launching the activity imports the image through the intent extra and starts
  # Linux when the extraction is done.
  EXTRA=()
  [ -n "$IMAGE_PATH" ] && EXTRA+=(--es image_path "$IMAGE_PATH")
  "$ADB" shell am start -n dev.tortix.app/.MainActivity --es session "$SESSION" "${EXTRA[@]}" >/dev/null
fi

# --- web desktop ----------------------------------------------------------------
if [ "$SESSION" = web ]; then
  URL="http://127.0.0.1:$WEB_PORT/vnc.html"
  "$ADB" forward tcp:$WEB_PORT tcp:$WEB_PORT >/dev/null
  echo "waiting for the web desktop"
  for i in $(seq 1 180); do
    code=$(curl -s -o /dev/null -w '%{http_code}' "$URL" || true)
    [ "$code" = 200 ] && break
    sleep 2
  done
  if [ "$code" = 200 ]; then
    echo "web desktop ready: $URL"
    [ "$OPEN" = 1 ] && open "$URL"
  else
    echo "web desktop did not come up (HTTP $code). Recent log:" >&2
    "$ADB" shell 'tail -20 /data/user/0/dev.tortix.app/no_backup/tortix/tortix/log/tortix-init.log' >&2 || true
    exit 1
  fi
fi
