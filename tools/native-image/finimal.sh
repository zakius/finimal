#!/bin/sh
# Starts finimal from the folder this script is in; /usr/bin/finimal links here.
app=$(dirname "$(readlink -f "$0")")
# Up to 0.10.24 finimal ran on Java and kept class caches of about 40 MB each.
for old in "${XDG_CACHE_HOME:-$HOME/.cache}"/finimal/finimal*.aot "${XDG_CACHE_HOME:-$HOME/.cache}"/finimal/finimal*.jsa; do
  [ ! -f "$old" ] || rm -f "$old"
done
# glibc gives each thread its own heap, up to 8 per core. Posters are decoded and freed on dozens of threads, and what
# they free stays resident in each heap.
export MALLOC_ARENA_MAX="${MALLOC_ARENA_MAX:-4}"
# libX11 parses the system's table of compose keys, 600 KB of text, before the window takes any input, unless it finds its
# own cache of the result in a private folder.
export XCOMPOSECACHE="${XCOMPOSECACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/finimal/compose}"
[ -d "$XCOMPOSECACHE" ] || mkdir -p -m 700 "$XCOMPOSECACHE"
# JNA would run ldconfig and read all it prints to learn these folders. A library elsewhere is still found by its name.
libs=/usr/lib64:/lib64:/usr/lib/x86_64-linux-gnu:/usr/lib:/lib
# New objects' share of the heap before a collection. By default it grows with the computer's memory, past what a whole
# session allocates, so nothing was ever freed. With 20 MB the first collection runs while a start prepares the rest of
# the app in the background. With 24 to 32 MB it came during the first click or scroll.
exec "$app/finimal" -Xmn20m -Djava.home="$app" -Dcompose.application.resources.dir="$app/resources" \
  -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
  -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
  -Djna.platform.library.path="$libs" \
  -Dfinimal.version=@VERSION@ "$@"
