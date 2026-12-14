#!/bin/sh
# Starts the GraalVM native-image build of finimal (a side-by-side test build). It shares the config, data and cache
# folders of the regular install, so don't run both at once.
app=$(dirname "$(readlink -f "$0")")
exec "$app/finimal" -Djava.home="$app" -Dcompose.application.resources.dir="$app/resources" \
  -Dskiko.rendering.laf.global=false -Dskiko.linux.autodpi=false \
  -Dskiko.library.path="$app" -Djna.boot.library.path="$app" -Djna.nounpack=true \
  -Dfinimal.version=0.10.22-native "$@"
