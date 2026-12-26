#!/bin/bash
# Smoke test of the installed package in a clean distribution container (see the linux-packages job in release.yml):
# the player check, then a start on Xvfb that must show the logged-out window under the window class the desktop entry
# names and keep running.
set -euo pipefail
export HOME=$(mktemp -d) DISPLAY=:9
timeout 120 finimal --check-player
Xvfb :9 -screen 0 1280x800x24 -nolisten tcp &
xvfb=$!
ready=0
for _ in $(seq 150); do
  if xwininfo -root >/dev/null 2>&1; then ready=1; break; fi
  kill -0 "$xvfb" 2>/dev/null || { echo "smoke: Xvfb exited before accepting connections" >&2; exit 1; }
  sleep 0.2
done
[ "$ready" = 1 ] || { echo "smoke: Xvfb did not answer on $DISPLAY within 30s" >&2; exit 1; }
finimal > "$HOME/app.log" 2>&1 &
pid=$!
fail() { echo "smoke: $*"; cat "$HOME/app.log"; exit 1; }
for _ in $(seq 60); do
  xwininfo -root -tree | grep -q '"finimal": ("com-zakius-finimal-desktop-MainKt"' && break
  kill -0 $pid 2>/dev/null || fail "the app exited"
  sleep 0.5
done
xwininfo -root -tree | grep -q '"finimal": ("com-zakius-finimal-desktop-MainKt"' || fail "no finimal window with the window class of the desktop entry"
# Long enough for the Compose warm-up frame, which renders after the first paint.
sleep 10
kill -0 $pid 2>/dev/null || fail "the app exited after showing its window"
! grep -E 'Exception|Error' "$HOME/app.log" || fail "the log has an exception"
echo "smoke: ok"
