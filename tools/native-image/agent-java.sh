#!/bin/bash
# Stands in for java in desktop/build/verify-run-command.txt: runs the same JVM command in finimal-graal:local under
# native-image-agent, which merges what the run reaches into config/. See README.md.
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
mkdir -p "$HOME/.cache/finimal-native"
# dbus-daemon needs the uid in /etc/passwd; its home must be /tmp, or the app can't write there and stalls.
echo "$(id -un):x:$(id -u):$(id -g)::/tmp:/bin/bash" > "$HOME/.cache/finimal-native/passwd"
exec docker run --rm --name "finimal-agent-$$" --network host -u "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$repo:$repo" -w "$PWD" -v "$HOME/.gradle/caches:$HOME/.gradle/caches:ro" \
  -v "$HOME/.cache/finimal-verify:$HOME/.cache/finimal-verify" \
  -v "$HOME/.cache/finimal-native/passwd:/etc/passwd:ro" -v /tmp/.X11-unix:/tmp/.X11-unix \
  -e DISPLAY -e XDG_CONFIG_HOME -e XDG_DATA_HOME -e XDG_CACHE_HOME -e FINIMAL_MPV_LOG -e FAKE_BUS -e AGENT_OPTS \
  finimal-graal:local bash "$here/inner.sh" "$here" "$@"
