#!/bin/bash
# Writes build/io.github.zakius.finimal.metainfo.xml, the AppStream metainfo that the packages install, with one release:
# the version in gradle.properties, dated by the commit it is built from. Discover and GNOME Software show both.
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(sed -n 's/^finimal.versionName=//p' gradle.properties)
mkdir -p build
sed -e "s|@VERSION@|$version|" -e "s|@DATE@|$(git log -1 --format=%cs)|" packaging/io.github.zakius.finimal.metainfo.xml \
  > build/io.github.zakius.finimal.metainfo.xml
