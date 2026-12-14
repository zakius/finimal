#!/bin/bash
# Compiles the desktop app with native-image in finimal-graal:local from config/ and extra/, and assembles the app
# folder in desktop/build/native/finimal-native. See README.md.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
V="$repo/.claude/skills/verify-finimal/finimal-verify"
"$V" build >/dev/null
cp=$(sed -n '/^-cp$/{n;p}' "$repo/desktop/build/verify-run-command.txt")
out="$repo/desktop/build/native"
rm -rf "$out"; mkdir -p "$out/image" "$out/finimal-native/lib" "$out/finimal-native/resources"
# Locale data only for English and Polish (44 MB less than all): track language names and number formats follow the
# system language only for the locales included.
docker build -q -t finimal-graal:local "$here" >/dev/null
docker run --rm --name "finimal-native-build-$$" -u "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$repo:$repo" -v "$HOME/.gradle/caches:$HOME/.gradle/caches:ro" \
  finimal-graal:local bash -c '
    native-image -J-Xmx20g --no-fallback -march=x86-64-v3 --enable-native-access=ALL-UNNAMED \
      -H:ConfigurationFileDirectories="$1/config,$1/extra" -H:IncludeLocales=en,pl \
      -cp "$2" com.zakius.finimal.desktop.MainKt -o "$3/image/finimal" &&
    cp /opt/graalvm/lib/libjawt.so "$3/finimal-native/lib/"' _ "$here" "$cp" "$out"
app="$out/finimal-native"
cp -a "$out/image/." "$app/"
# AWT reads java.home/lib: Skia's JAWT loads libjawt.so from there (native-image doesn't emit it), and the font setup
# asks fontconfig only when that folder exists.
skiko=$(tr ':' '\n' <<<"$cp" | grep skiko-awt-runtime-linux-x64)
unzip -q -o -j "$skiko" libskiko-linux-x64.so -d "$app"
unzip -q -o -j "$repo/desktop/build/jna/jna.jar" com/sun/jna/linux-x86-64/libjnidispatch.so -d "$app"
cp "$here/finimal.sh" "$app/"
echo "$app"
