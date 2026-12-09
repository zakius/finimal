#!/bin/sh
# Starts finimal from the jpackage image at @APPDIR@ (/app/finimal in the Flatpak).
# The first start writes the app's classes to a class-data archive in the cache. The JVM rebuilds it after an update.
cache="${XDG_CACHE_HOME:-$HOME/.cache}/finimal"
[ -d "$cache" ] || mkdir -p "$cache"
is_check=0
for arg in "$@"; do
  [ "$arg" = "--check-player" ] && is_check=1
done
if [ "$is_check" -eq 0 ]; then
  export JAVA_TOOL_OPTIONS="-XX:SharedArchiveFile=$cache/finimal.jsa -XX:+AutoCreateSharedArchive -Xlog:cds=off -Xlog:cds+dynamic=off"
fi
exec @APPDIR@/bin/finimal "$@"
