#!/bin/bash
# Builds dist/finimal_<version>_amd64.deb and dist/finimal-<version>-1.x86_64.rpm around the native image. Both install
# to /opt/finimal with /usr/bin/finimal and play through the system's libmpv, so that gets its fixes from system updates
# (the Flatpak bundles its own).
# rpmbuild comes from the host (on Ubuntu, the rpm package) or, if missing, a Fedora container.
# Usage: tools/linux-packages.sh [--no-build]
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(sed -n 's/^finimal.versionName=//p' gradle.properties)
[ "${1:-}" = --no-build ] || tools/native-image/build-native.sh
tools/metainfo.sh
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
root=$stage/root
mkdir -p "$root/opt" "$root/usr/bin" "$root/usr/share/applications" "$root/usr/share/icons/hicolor/scalable/apps" "$root/usr/share/metainfo" dist
cp -a desktop/build/native/finimal "$root/opt/"
ln -s /opt/finimal/finimal.sh "$root/usr/bin/finimal"
install -m644 packaging/io.github.zakius.finimal.desktop "$root/usr/share/applications/"
install -m644 packaging/finimal.svg "$root/usr/share/icons/hicolor/scalable/apps/io.github.zakius.finimal.svg"
install -m644 build/io.github.zakius.finimal.metainfo.xml "$root/usr/share/metainfo/"

mkdir "$root/DEBIAN"
cat > "$root/DEBIAN/control" <<CONTROL
Package: finimal
Version: $version
Architecture: amd64
Maintainer: zakius <zakius@users.noreply.github.com>
Depends: libmpv2, libgl1, libc6 (>= 2.34), zlib1g, libx11-6, libxext6, libxi6, libxrandr2, libxrender1, libxtst6, libfontconfig1, libfreetype6
Section: video
Priority: optional
Installed-Size: $(du -sk "$root" | cut -f1)
Homepage: https://github.com/zakius/finimal
Description: Jellyfin client for movies and TV
 Goes straight to your movie and TV libraries, keeps play state locally so series never restart from
 episode 1, buffers to the end of the episode on disk, and plays through mpv.
CONTROL
# Up to 0.10.24 the package ran on Java and wrote a class cache here, which the package manager doesn't know about.
cat > "$root/DEBIAN/postinst" <<'POSTINST'
#!/bin/sh
rm -f /opt/finimal/finimal-*.aot /opt/finimal/finimal-*.jsa
POSTINST
chmod 755 "$root/DEBIAN/postinst"
dpkg-deb --root-owner-group -Zxz -b "$root" "dist/finimal_${version}_amd64.deb" > /dev/null
rm -r "$root/DEBIAN"

cp packaging/finimal.spec "$stage/"
build="rpmbuild -bb --define '_topdir /tmp/rpmbuild' --define 'stage $root' --define 'version $version' $stage/finimal.spec && cp /tmp/rpmbuild/RPMS/x86_64/finimal-$version-1.x86_64.rpm $PWD/dist/"
if command -v rpmbuild > /dev/null; then bash -c "$build"
else
  docker run --rm -v "$stage:$stage" -v "$PWD/dist:$PWD/dist" fedora:latest bash -c \
    "dnf -q -y install rpm-build > /dev/null && $build && chown $(id -u):$(id -g) $PWD/dist/*.rpm"
fi
ls -l dist/finimal_"$version"_amd64.deb dist/finimal-"$version"-1.x86_64.rpm
