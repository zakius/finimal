#!/bin/bash
# PID 1 in the agent container: a private session bus with fake-bus.py, then java under the tracing agent.
here=$1; shift
eval "$(dbus-daemon --session --fork --print-address=1 | sed 's/^/export DBUS_SESSION_BUS_ADDRESS=/')"
python3 "$here/fake-bus.py" >> "${FINIMAL_MPV_LOG%/*}/fake-bus.log" 2>&1 &
sleep 0.5
# Without the two filters off, the agent skips JNI calls from JDK code (AWT's fontconfig and X11 callbacks), which
# native-image does not register on its own.
exec java -agentlib:native-image-agent=config-merge-dir="$here/config",builtin-caller-filter=false,builtin-heuristic-filter=false "$@"
