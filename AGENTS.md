# finimal

A Jellyfin client for Android, Linux and Windows. Read [docs/design.md](docs/design.md) before you change behaviour: it holds the product rules.

## Building and testing

- `tools/gradle-in-container.sh <gradle tasks>` builds in a container the way CI does (`--continue :core:test :desktop:test assembleDebug`), one build at a time across checkouts. Its header names the one test that fails there anyway.
- Test against the throwaway test Jellyfin on `localhost:8097`. The server on `:8096` is the maintainer's real one: never point the app or a test at it.
- To prove a change in the real app, use the `verify-finimal` skill in `.claude/skills/`.

## Releasing

- Bump `finimal.versionCode` and `finimal.versionName` in `gradle.properties`, commit `Release X.Y.Z` with the release notes as its body, and run `tools/ship.sh`. ship.sh runs only on branch `main`; from a worktree, do its steps by hand in the same order.
- Never regenerate the release signing key. Obtainium updates need the same key forever; a new key makes every user reinstall.

## Promo and store copy

Write for a Jellyfin user who has never heard of finimal: plain benefits ("opens instantly", "plays any video format", "picks up where you left off"), not the design vocabulary of the README (direct play, transcodes, mpv, home rows). Don't sell what the app lacks. Keep each claim true per platform: the desktop has no offline playback, and "plays any format" holds only on the desktop.

The old name (plainfin) and why some names still use it: [trivia.md](trivia.md).
