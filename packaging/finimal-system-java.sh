#!/bin/sh
# Starts finimal from @APPDIR@ (/opt/finimal in the deb and rpm) on the system's Java. It picks the newest installed
# Java 21 or later that has the desktop (X11) libraries, using pure POSIX shell builtins (zero subprocess forks).
# Package install runs `finimal --train-aot` to pre-build a system Project Leyden AOT cache (Java 25+) or AppCDS
# archive (Java 21-24) under @APPDIR@ so even Launch #1 is fast; if system Java updates later, a per-user cache
# under $XDG_CACHE_HOME/finimal is built automatically.
app=@APPDIR@
java=
best=0
fullver=

check_home() {
  [ -x "$1/bin/java" ] && [ -e "$1/lib/libawt_xawt.so" ] && [ -r "$1/release" ] || return 0
  ver=
  raw=
  while IFS= read -r line; do
    case "$line" in
      JAVA_VERSION=*)
        raw="${line#JAVA_VERSION=\"}"
        raw="${raw%\"}"
        ver="${raw%%[!0-9]*}"
        break
        ;;
    esac
  done < "$1/release"
  if [ -n "$ver" ] && [ "$ver" -ge 21 ] && [ "$ver" -gt "$best" ]; then
    java="$1/bin/java"
    best=$ver
    fullver="$raw"
  fi
}

# Prefer non-symlink directories under /usr/lib/jvm first to avoid scanning the same JDK multiple times.
for home in /usr/lib/jvm/*; do
  [ -L "$home" ] && continue
  check_home "$home"
done
if [ -z "$java" ]; then
  for home in /usr/lib/jvm/*; do
    [ -L "$home" ] || continue
    check_home "$home"
  done
fi
if [ -z "$java" ] && path_java=$(command -v java 2>/dev/null); then
  path_java=$(readlink -f "$path_java" 2>/dev/null || printf '%s' "$path_java")
  path_home="${path_java%/bin/java}"
  check_home "$path_home"
fi
if [ -z "$java" ]; then
  echo "finimal needs Java 21 or newer, with the desktop part (not a headless runtime)." >&2
  exit 1
fi

# Resolve single joined jar directly when present (avoids wildcard readdir and keeps classpath order fixed for CDS/AOT).
cp=
for jar in "$app"/*.jar; do
  [ -e "$jar" ] || continue
  if [ -z "$cp" ]; then
    cp="$jar"
  else
    cp="$app/*"
    break
  fi
done
[ -n "$cp" ] || cp="$app/*"

# --enable-native-access disables the CDS full module graph on JDK 21-23 (which don't warn on JNI anyway).
native_access=
[ "$best" -ge 24 ] && native_access="--enable-native-access=ALL-UNNAMED"

# SerialGC is compatible with CDS/AOT archived heap objects starting on JDK 23; on JDK 21-22 cap G1 threads.
gc_opt="-XX:ParallelGCThreads=2 -XX:ConcGCThreads=1"
[ "$best" -ge 23 ] && gc_opt="-XX:+UseSerialGC"

is_check=0
is_train=0
for arg in "$@"; do
  [ "$arg" = "--check-player" ] && is_check=1
  [ "$arg" = "--train-aot" ] && is_train=1
done

# Installer / manual pre-training mode: writes a system-wide cache in $app if writable (root), else in user cache.
if [ "$is_train" -eq 1 ]; then
  if [ -w "$app" ]; then
    target_dir="$app"
  else
    target_dir="${XDG_CACHE_HOME:-$HOME/.cache}/finimal"
    [ -d "$target_dir" ] || mkdir -p "$target_dir"
  fi
  if [ "$best" -ge 25 ]; then
    out="$target_dir/finimal-@VERSION@-jdk${fullver}.aot"
    tmp_out="$out.$$"
    "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:AOTCacheOutput="$tmp_out" -Xlog:aot=off -Xlog:cds=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt --train-aot
    rc=$?
    if [ "$rc" -eq 0 ] && [ -f "$tmp_out" ]; then
      chmod 644 "$tmp_out" 2>/dev/null || true
      for old in "$target_dir"/finimal-*.aot "$target_dir"/finimal-*.jsa; do
        [ -f "$old" ] && [ "$old" != "$tmp_out" ] && rm -f "$old"
      done
      mv -f "$tmp_out" "$out" 2>/dev/null || rm -f "$tmp_out"
    else
      rm -f "$tmp_out"
    fi
    exit $rc
  else
    out="$target_dir/finimal-@VERSION@-jdk${fullver}.jsa"
    tmp_out="$out.$$"
    "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:ArchiveClassesAtExit="$tmp_out" -Xlog:cds=off -Xlog:cds+dynamic=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt --train-aot
    rc=$?
    if [ "$rc" -eq 0 ] && [ -f "$tmp_out" ]; then
      chmod 644 "$tmp_out" 2>/dev/null || true
      for old in "$target_dir"/finimal-*.aot "$target_dir"/finimal-*.jsa; do
        [ -f "$old" ] && [ "$old" != "$tmp_out" ] && rm -f "$old"
      done
      mv -f "$tmp_out" "$out" 2>/dev/null || rm -f "$tmp_out"
    else
      rm -f "$tmp_out"
    fi
    exit $rc
  fi
fi

# Never poison the GUI AOT/CDS cache with a headless --check-player run.
if [ "$is_check" -eq 1 ]; then
  exec "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
    -Dcompose.application.resources.dir="$app/resources" \
    -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
    -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
    -Dfinimal.version=@VERSION@ \
    -cp "$cp" com.zakius.finimal.desktop.MainKt "$@"
fi

cache="${XDG_CACHE_HOME:-$HOME/.cache}/finimal"

if [ "$best" -ge 25 ]; then
  sys_aot="$app/finimal-@VERSION@-jdk${fullver}.aot"
  user_aot="$cache/finimal-@VERSION@-jdk${fullver}.aot"
  if [ -f "$sys_aot" ]; then
    exec "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:AOTCache="$sys_aot" -XX:AOTMode=auto -Xlog:aot=off -Xlog:cds=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt "$@"
  elif [ -f "$user_aot" ]; then
    exec "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:AOTCache="$user_aot" -XX:AOTMode=auto -Xlog:aot=off -Xlog:cds=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt "$@"
  else
    [ -d "$cache" ] || mkdir -p "$cache"
    tmp_aot="$user_aot.$$"
    "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:AOTCacheOutput="$tmp_aot" -Xlog:aot=off -Xlog:cds=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt "$@" &
    child=$!
    trap 'kill -TERM "$child" 2>/dev/null; wait "$child"' TERM INT
    wait "$child"
    rc=$?
    while kill -0 "$child" 2>/dev/null; do wait "$child"; rc=$?; done
    if [ -f "$tmp_aot" ]; then
      for old in "$cache"/finimal-*.aot; do
        [ -f "$old" ] && [ "$old" != "$tmp_aot" ] && rm -f "$old"
      done
      mv -f "$tmp_aot" "$user_aot" 2>/dev/null || rm -f "$tmp_aot"
    fi
    exit $rc
  fi
else
  sys_jsa="$app/finimal-@VERSION@-jdk${fullver}.jsa"
  if [ -f "$sys_jsa" ]; then
    exec "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:SharedArchiveFile="$sys_jsa" -Xlog:cds=off -Xlog:cds+dynamic=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt "$@"
  else
    [ -d "$cache" ] || mkdir -p "$cache"
    exec "$java" $native_access $gc_opt -XX:TieredStopAtLevel=1 -XX:CICompilerCount=2 \
      -XX:SharedArchiveFile="$cache/finimal-@VERSION@-jdk${fullver}.jsa" -XX:+AutoCreateSharedArchive -Xlog:cds=off -Xlog:cds+dynamic=off \
      -Dcompose.application.resources.dir="$app/resources" \
      -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
      -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
      -Dfinimal.version=@VERSION@ \
      -cp "$cp" com.zakius.finimal.desktop.MainKt "$@"
  fi
fi
