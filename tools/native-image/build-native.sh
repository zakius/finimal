#!/bin/bash
# Compiles the desktop app with native-image in finimal-graal:local from config/ and extra/, assembles the app folder
# in desktop/build/native/finimal-native and packs it as dist/finimal-<version>-linux-x64-native.tar.xz. See README.md.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
version=$(sed -n 's/^finimal.versionName=//p' "$repo/gradle.properties")
V="$repo/.claude/skills/verify-finimal/finimal-verify"
"$V" build >/dev/null
cp=$(sed -n '/^-cp$/{n;p}' "$repo/desktop/build/verify-run-command.txt")
gradle_home=${GRADLE_USER_HOME:-$HOME/.gradle}
out="$repo/desktop/build/native"
rm -rf "$out"; mkdir -p "$out/image" "$out/finimal-native/lib" "$out/finimal-native/resources"
docker build -q -t finimal-graal:local "$here" >/dev/null
# Locale data only for English and Polish (44 MB less than all): track language names and number formats follow the
# system language only for the locales included.
# sun.awt.X11 is opened for Main.kt's nameNativeImageWindowClass.
# -march=compatibility: the default (x86-64-v3) needs AVX2, which Celeron and Pentium laptop CPUs lacked until 2020.
docker run --rm --name "finimal-native-build-$$" -u "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$repo:$repo" -v "$gradle_home/caches:$gradle_home/caches:ro" \
  finimal-graal:local bash -c '
    native-image -J-Xmx10g --no-fallback -march=compatibility --enable-native-access=ALL-UNNAMED \
      --add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED \
      -H:ConfigurationFileDirectories="$1/config,$1/extra" -H:IncludeLocales=en,pl \
      -cp "$2" com.zakius.finimal.desktop.MainKt -o "$3/image/finimal" &&
    cp /opt/graalvm/lib/libjawt.so "$3/finimal-native/lib/" &&
    mkdir -p "$3/finimal-native/legal/graalvm" &&
    cp -r /opt/graalvm/LICENSE.txt /opt/graalvm/LICENSE_NATIVEIMAGE.txt /opt/graalvm/THIRD_PARTY_LICENSE.txt /opt/graalvm/legal/. \
      "$3/finimal-native/legal/graalvm/" &&
    v=$(sed -n "s/^JAVA_RUNTIME_VERSION=\"\(.*\)\"/\1/p" /opt/graalvm/release) &&
    echo "The binary contains the runtime of GraalVM Community $v (source: https://github.com/graalvm/graalvm-ce-builds/releases)." \
      > "$3/finimal-native/legal/graalvm/SOURCE"' _ "$here" "$cp" "$out"
app="$out/finimal-native"
cp -a "$out/image/." "$app/"
# AWT reads java.home/lib: Skia's JAWT loads libjawt.so from there (native-image doesn't emit it), and the font setup
# asks fontconfig only when that folder exists.
skiko=$(tr ':' '\n' <<<"$cp" | grep skiko-awt-runtime-linux-x64)
unzip -q -o -j "$skiko" libskiko-linux-x64.so -d "$app"
unzip -q -o -j "$repo/desktop/build/jna/jna.jar" com/sun/jna/linux-x86-64/libjnidispatch.so -d "$app"
sed "s|@VERSION@|$version|" "$here/finimal.sh" > "$app/finimal.sh"
chmod 755 "$app/finimal.sh"
cp "$here/install.sh" "$here/io.github.zakius.finimal.native.desktop" "$app/"
cp "$repo/LICENSE" "$app/legal/"
cp "$repo/packaging/finimal.svg" "$app/io.github.zakius.finimal.svg"
mkdir -p "$repo/dist"
tar -C "$out" -cJf "$repo/dist/finimal-$version-linux-x64-native.tar.xz" finimal-native
echo "$app"
