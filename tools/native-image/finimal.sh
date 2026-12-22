#!/bin/sh
# Starts finimal from the folder this script is in; /usr/bin/finimal links here.
app=$(dirname "$(readlink -f "$0")")
# Up to 0.10.24 finimal ran on Java and kept class caches of about 40 MB each.
for old in "${XDG_CACHE_HOME:-$HOME/.cache}"/finimal/finimal*.aot "${XDG_CACHE_HOME:-$HOME/.cache}"/finimal/finimal*.jsa; do
  [ ! -f "$old" ] || rm -f "$old"
done
exec "$app/finimal" -Djava.home="$app" -Dcompose.application.resources.dir="$app/resources" \
  -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
  -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
  -Dfinimal.version=@VERSION@ "$@"
