#!/bin/bash
# Compares the last JVM rpm, 0.10.24 (system Java 25 + its AOT cache), with the native build on one Xvfb, logged in to the test
# server, with the same warmed caches. Runs alternate between builds. Per run, in ms from launch:
#   window  the window maps          content  the Libraries rows are drawn (the Swing fast-start panel, from cache)
#   grid    a click on Movies, sent as soon as content shows, has opened the library grid (needs Compose running)
# then 5 rounds of Escape / click Movies (ms from input to the screen changing), CPU time, and memory.
# Usage: startup-bench.sh [rounds]. FIRST_CLICK_MS delays the first click (0: as soon as the rows show).
# The rpm build is /opt/finimal and /usr/bin/finimal copied to ~/.cache/finimal-native/rpm, with app= in the launcher
# pointed at the copy and `finimal --train-aot` run once; the native build is build-native.sh's output.
set -u
repo=$(cd "$(dirname "$0")/../.." && pwd)
fn=$HOME/.cache/finimal-native; out=$fn/bench; mkdir -p "$out"
declare -A cmd=([rpm]="$fn/rpm/finimal" [native]="$repo/desktop/build/native/finimal/finimal.sh")
n=${1:-8}
exec 2>/dev/null
d=:93; Xvfb $d -screen 0 1600x1000x24 -nolisten tcp >/dev/null 2>&1 & xvfb=$!; sleep 1
export DISPLAY=$d
login=$(curl -sf -X POST http://localhost:8097/Users/AuthenticateByName -H 'Authorization: MediaBrowser Client="bench", Device="bench", DeviceId="bench-startup", Version="1"' -H 'Content-Type: application/json' -d '{"Username":"test","Pw":"test"}')
tok=$(jq -r .AccessToken <<<"$login"); uid=$(jq -r .User.Id <<<"$login" | sed -E 's/(.{8})(.{4})(.{4})(.{4})(.{12})/\1-\2-\3-\4-\5/')
for b in rpm native; do
  mkdir -p "$out/$b/config/finimal" "$out/$b/data" "$out/$b/cache"
  jq -n --arg t "$tok" --arg u "$uid" '{baseUrl:"http://localhost:8097", token:$t, userId:$u, deviceId:"bench-startup", accounts:([{userId:$u,name:"test",token:$t}]|tostring)}' > "$out/$b/config/finimal/settings.json"
done
now() { date +%s%3N; }
crop() { import -silent -window root -crop 70x22+185+188 +repage -depth 8 gray:- 2>/dev/null | md5sum | cut -c1-12; }
is_label() { import -silent -window root -crop 70x22+185+188 +repage -colorspace gray -format '%[fx:minima<0.2 && maxima>0.8]' info: 2>/dev/null; }
# Waits until the crop's hash is (want=same) or isn't (want=diff) $2; prints ms since $3, or "timeout".
wait_crop() {
  local want=$1 ref=$2 t0=$3 h
  while [ $(( $(now) - t0 )) -lt 5000 ]; do
    h=$(crop)
    if { [ "$want" = same ] && [ "$h" = "$ref" ]; } || { [ "$want" = diff ] && [ "$h" != "$ref" ]; }; then echo $(( $(now) - t0 )); return; fi
  done
  echo timeout
}
cpu_ms() { awk '{print ($14+$15)*10}' /proc/$1/stat; }
mem() { awk '/^(VmRSS|VmHWM)/{printf "%s=%dMB ", $1, $2/1024}' /proc/$1/status | tr -d :; }
run() {
  local i
  local b=$1 tag=$2 t0 tw= tc= tg label pid lat=() t
  xdotool mousemove 217 198
  t0=$(now)
  XDG_CONFIG_HOME=$out/$b/config XDG_DATA_HOME=$out/$b/data XDG_CACHE_HOME=$out/$b/cache ${cmd[$b]} >> "$out/$b/app.log" 2>&1 & pid=$!
  while [ -z "$tc" ] && [ $(( $(now) - t0 )) -lt 30000 ]; do
    [ -z "$tw" ] && xdotool search --onlyvisible --name '^finimal$' >/dev/null 2>&1 && tw=$(( $(now) - t0 ))
    [ -n "$tw" ] && [ "$(is_label)" = 1 ] && tc=$(( $(now) - t0 ))
  done
  label=$(crop)
  # A click that lands while the fast-start panel hands over to Compose is lost, so click again every 300 ms.
  local tg=timeout clicks=0 tc2
  # FIRST_CLICK_MS: wait that long after launch before the first click (0: click as soon as content shows).
  while [ $(( $(now) - t0 )) -lt "${FIRST_CLICK_MS:-0}" ]; do sleep 0.01; done
  while [ $(( $(now) - t0 )) -lt 30000 ]; do
    xdotool mousemove 218 199 click 1; clicks=$((clicks + 1)); tc2=$(now)
    while [ $(( $(now) - tc2 )) -lt 300 ]; do [ "$(crop)" != "$label" ] && tg=$(( $(now) - t0 )) && break 2; done
  done
  local cpu_grid; cpu_grid=$(cpu_ms $pid)
  if [ "$tg" = timeout ]; then
    echo "$tag $b window=${tw:-timeout} content=${tc:-timeout} grid=FROZEN clicks=$clicks cpu=$(cpu_ms $pid)ms"
    kill $pid; wait $pid 2>/dev/null; return
  fi
  sleep 1
  local h; h=$(crop)
  for i in 1 2 3 4 5; do
    t=$(now); xdotool key Escape; lat+=("back=$(wait_crop diff "$h" "$t")"); sleep 0.5; h=$(crop)
    xdotool mousemove 217 198 sleep 0.1 mousemove 218 199; t=$(now); xdotool click 1; lat+=("open=$(wait_crop diff "$h" "$t")"); sleep 0.5; h=$(crop)
  done
  local idle; idle=$(mem $pid)
  # Play Test Movie for 10 s for memory during playback.
  xdotool mousemove 696 452 sleep 0.1 click 1; sleep 10
  local play; play=$(mem $pid)
  xdotool key Escape; sleep 1
  echo "$tag $b window=${tw:-timeout} content=${tc:-timeout} grid=$tg clicks=$clicks cpu_at_grid=${cpu_grid}ms | ${lat[*]} | idle: $idle| playing: $play"
  kill $pid; wait $pid 2>/dev/null
}
run rpm warmup; run native warmup
for i in $(seq "$n"); do
  if [ $((i % 2)) = 1 ]; then run rpm "#$i"; run native "#$i"; else run native "#$i"; run rpm "#$i"; fi
done
kill $xvfb
