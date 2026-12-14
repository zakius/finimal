#!/bin/sh
# Installs this folder for the current user: the app in ~/.local/opt/finimal-native, a menu entry and the icon.
# Run it again from a newer download to update. finimal needs the system's libmpv (libmpv2 or mpv-libs).
set -eu
src=$(dirname "$(readlink -f "$0")")
data=${XDG_DATA_HOME:-$HOME/.local/share}
dest=$HOME/.local/opt/finimal-native
mkdir -p "$dest" "$data/applications" "$data/icons/hicolor/scalable/apps"
[ "$src" = "$dest" ] || { rm -rf "$dest"; cp -a "$src" "$dest"; }
sed "s|@APPDIR@|$dest|" "$src/io.github.zakius.finimal.native.desktop" > "$data/applications/io.github.zakius.finimal.native.desktop"
cp "$src/io.github.zakius.finimal.svg" "$data/icons/hicolor/scalable/apps/"
"$dest/finimal.sh" --check-player
echo "Installed in $dest; start it from the menu as \"finimal (native)\"."
