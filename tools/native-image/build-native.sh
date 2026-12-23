#!/bin/bash
# Compiles the desktop app with native-image in finimal-graal:local and assembles the app folder in
# desktop/build/native/finimal, which the .deb, .rpm and Flatpak install. See README.md.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
repo=$(cd "$here/../.." && pwd)
version=$(sed -n 's/^finimal.versionName=//p' "$repo/gradle.properties")
"$repo/.claude/skills/verify-finimal/finimal-verify" build >/dev/null
(cd "$repo" && ./gradlew -q :desktop:nativeLibs)
cp=$(sed -n '/^-cp$/{n;p}' "$repo/desktop/build/verify-run-command.txt")
gradle_home=${GRADLE_USER_HOME:-$HOME/.gradle}
out="$repo/desktop/build/native"
app="$out/finimal"
rm -rf "$out"; mkdir -p "$out/image" "$out/jni" "$app/lib" "$app/resources" "$app/legal/graalvm"
# Skia's and JNA's libraries, prepared by :desktop:nativeLibs.
cp "$repo"/desktop/build/native-libs/*.so "$app/"
docker build -q -t finimal-graal:local "$here" >/dev/null
# Locale data only for English and Polish (44 MB less than all): track language names and number formats follow the
# system language only for the locales included.
# sun.awt.X11 is opened for Main.kt's nameNativeImageWindowClass.
# -march=compatibility: the default (x86-64-v3) needs AVX2, which Celeron and Pentium laptop CPUs lacked until 2020.
# OkHttp's own arguments include every charset Java knows, 6 MB of tables. Its others are repeated here.
docker run --rm --name "finimal-native-build-$$" -u "$(id -u):$(id -g)" -e HOME=/tmp \
  -v "$repo:$repo" -v "$gradle_home/caches:$gradle_home/caches:ro" \
  finimal-graal:local bash -c '
    set -e
    here=$1 cp=$2 out=$3 app=$4 jdk=/opt/graalvm
    java -cp "$cp" "$here/JniConfig.java" "$jdk"/lib/lib{awt,awt_xawt,awt_headless,fontmanager,javajpeg,lcms,jawt}.so \
      "$app"/*.so > "$out/jni/reachability-metadata.json"
    javac -cp "$jdk/lib/svm/builder/svm.jar:$cp" -d "$out/substitutions" "$here/substitutions/Substitutions.java"
    # Java looks for certificates and hashes in these, too: Kerberos, smart cards, LDAP servers. HTTPS needs none of them.
    grep -vE "^security.provider.*=(SunSASL|SunJGSS|XMLDSig|SunPCSC|JdkLDAP|JdkSASL|SunPKCS11)" "$jdk/conf/security/java.security" |
      awk "/^security.provider/ { sub(/[0-9]+/, ++n) } { print }" > "$out/java.security"
    native-image -J-Xmx10g -J-Djava.security.properties=="$out/java.security" --no-fallback -march=compatibility --enable-native-access=ALL-UNNAMED \
      --add-opens=java.desktop/sun.awt.X11=ALL-UNNAMED \
      --exclude-config okhttp-jvm native-image.properties \
      --enable-http --enable-https --features=okhttp3.internal.graal.OkHttpFeature \
      -H:ConfigurationFileDirectories="$here/config,$here/extra,$out/jni" -H:IncludeLocales=en,pl \
      -cp "$cp:$out/substitutions" com.zakius.finimal.desktop.MainKt -o "$out/image/finimal"
    # AWT reads java.home/lib: Skia loads libjawt.so from there (native-image does not emit it), and the font setup asks
    # fontconfig only when that folder exists.
    cp "$jdk/lib/libjawt.so" "$app/lib/"
    cp -r "$jdk"/{LICENSE,LICENSE_NATIVEIMAGE,THIRD_PARTY_LICENSE}.txt "$jdk"/legal/. "$app/legal/graalvm/"
    v=$(sed -n "s/^JAVA_RUNTIME_VERSION=\"\(.*\)\"/\1/p" "$jdk/release")
    echo "The binary contains the runtime of GraalVM Community $v (source: https://github.com/graalvm/graalvm-ce-builds/releases)." \
      > "$app/legal/graalvm/SOURCE"' _ "$here" "$cp" "$out" "$app"
cp -a "$out/image/." "$app/"
rm "$app/libinstrument.so" # only Java agents load it, and it needs a libjli.so that native-image doesn't emit
cp "$repo/LICENSE" "$app/legal/"
sed "s|@VERSION@|$version|" "$here/finimal.sh" > "$app/finimal.sh"
chmod 755 "$app/finimal.sh"
echo "$app"
