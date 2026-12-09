#!/bin/bash
# Builds dist/finimal_<version>_amd64.deb and dist/finimal-<version>-1.x86_64.rpm from the release app image. Both
# install to /opt/finimal with /usr/bin/finimal and run on the system's Java 21+ and libmpv, so those get their fixes
# from system updates (the Flatpak bundles its own).
# The jars are repacked uncompressed so the package's xz compresses across all classes: 20 MB down to 9 MB.
# rpmbuild comes from the host (on Ubuntu, the rpm package) or, if missing, a Fedora container.
# Usage: tools/linux-packages.sh [--no-gradle]
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(sed -n 's/^finimal.versionName=//p' gradle.properties)
[ "${1:-}" = --no-gradle ] || ./gradlew -q :desktop:createReleaseDistributable
tools/metainfo.sh
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
root=$stage/root
mkdir -p "$root/opt" "$root/usr/bin" "$root/usr/share/applications" "$root/usr/share/icons/hicolor/scalable/apps" "$root/usr/share/metainfo" dist
app=$PWD/desktop/build/compose/binaries/main-release/app/finimal/lib/app
mkdir -p "$root/opt/finimal"
cp -a "$app"/libskiko-*.so "$root/opt/finimal/"
[ ! -f "$app/libjnidispatch.so" ] || cp -a "$app/libjnidispatch.so" "$root/opt/finimal/"
[ ! -d "$app/resources" ] || cp -a "$app/resources" "$root/opt/finimal/"
cp -a "$app"/*.jar "$root/opt/finimal/"
sed -e 's|@APPDIR@|/opt/finimal|' -e "s|@VERSION@|$version|" packaging/finimal-system-java.sh > "$root/usr/bin/finimal"
chmod 755 "$root/usr/bin/finimal"
install -m644 packaging/io.github.zakius.finimal.desktop "$root/usr/share/applications/"
install -m644 packaging/finimal.svg "$root/usr/share/icons/hicolor/scalable/apps/io.github.zakius.finimal.svg"
install -m644 build/io.github.zakius.finimal.metainfo.xml "$root/usr/share/metainfo/"

mkdir "$root/DEBIAN"
cat > "$root/DEBIAN/control" <<CONTROL
Package: finimal
Version: $version
Architecture: amd64
Maintainer: zakius <zakius@users.noreply.github.com>
Depends: java21-runtime, libmpv2, libgl1
Section: video
Priority: optional
Installed-Size: $(du -sk "$root" | cut -f1)
Homepage: https://github.com/zakius/finimal
Description: Jellyfin client for movies and TV
 Goes straight to your movie and TV libraries, keeps play state locally so series never restart from
 episode 1, buffers to the end of the episode on disk, and plays through mpv.
CONTROL
cat > "$root/DEBIAN/postinst" <<'POSTINST'
#!/bin/sh
[ "$1" = configure ] && /usr/bin/finimal --train-aot >/dev/null 2>&1 || true
POSTINST
cat > "$root/DEBIAN/postrm" <<'POSTRM'
#!/bin/sh
if [ "$1" = remove ] || [ "$1" = purge ]; then
  rm -f /opt/finimal/finimal-*.aot /opt/finimal/finimal-*.jsa
fi
POSTRM
chmod 755 "$root/DEBIAN/postinst" "$root/DEBIAN/postrm"
dpkg-deb --root-owner-group -Zxz -b "$root" "dist/finimal_${version}_amd64.deb" > /dev/null
rm -r "$root/DEBIAN"

cp packaging/finimal.spec "$stage/"
build="rpmbuild -bb --define '_topdir /tmp/rpmbuild' --define 'stage $root' --define 'version $version' $stage/finimal.spec && cp /tmp/rpmbuild/RPMS/x86_64/*.rpm $PWD/dist/"
if command -v rpmbuild > /dev/null; then bash -c "$build"
else
  docker run --rm -v "$stage:$stage" -v "$PWD/dist:$PWD/dist" fedora:latest bash -c \
    "dnf -q -y install rpm-build > /dev/null && $build && chown $(id -u):$(id -g) $PWD/dist/*.rpm"
fi
ls -l dist/finimal_"$version"_amd64.deb dist/finimal-"$version"-1.x86_64.rpm
