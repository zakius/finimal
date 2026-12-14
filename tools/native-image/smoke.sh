#!/bin/bash
# Smoke test of the native build in a clean distribution container (see the linux-native job in release.yml):
# the player check, then a start on Xvfb that must show the logged-out window under the regular window class and keep
# running. Usage: smoke.sh <app folder>
set -euo pipefail
app=$1
export HOME=$(mktemp -d) DISPLAY=:9
timeout 120 "$app/finimal.sh" --check-player
Xvfb :9 -screen 0 1280x800x24 -nolisten tcp &
for _ in $(seq 50); do [ -e /tmp/.X11-unix/X9 ] && break; sleep 0.1; done
"$app/finimal.sh" > "$HOME/app.log" 2>&1 &
pid=$!
fail() { echo "smoke: $*"; cat "$HOME/app.log"; exit 1; }
for _ in $(seq 60); do
  xwininfo -root -tree | grep -q '"finimal": ("com-zakius-finimal-desktop-MainKt"' && break
  kill -0 $pid 2>/dev/null || fail "the app exited"
  sleep 0.5
done
xwininfo -root -tree | grep -q '"finimal": ("com-zakius-finimal-desktop-MainKt"' || fail "no finimal window with the regular window class"
# Long enough for the Compose warm-up frame, which renders after the first paint.
sleep 10
kill -0 $pid 2>/dev/null || fail "the app exited after showing its window"
! grep -E 'Exception|Error' "$HOME/app.log" || fail "the log has an exception"
echo "smoke: ok"
