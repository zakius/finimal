# Search

The magnifier on the Libraries bar opens a search screen across all libraries, with the field focused. Each library's bar also has a magnifier that opens a `Search` field above the sort chips, which filters that library.

## Sub-features

- `search-global` finds movies and series across libraries as you type.
- `search-empty` shows `Type to search` before input and `No results for “…”` for no match.
- `search-library` filters one library's grid.

## How to get to it (user POV)

- Libraries → the magnifier (top right).
- Libraries → a library → the magnifier (top right), then type into the `Search` field.

## Driving it with finimal-verify

Preconditions:

- Launched as `test`. Libraries screen shown.

- **Open.** Run `$V xy 1268 132` and `$V wait "Type to search"`. Run `$V shot search-open`.
- **Match.** Run `$V type subs` and `$V wait "Subs Test"`. Only `Subs Test (2022)` shows. Run `$V shot search-match`.
- **No match.** Run `$V key ctrl+a` and `$V type zzzz`, then `$V wait "No results"` and `$V shot search-none`.
- **In a library.** Run `$V key Escape`, `$V click Movies`, `$V wait "Date added"`, `$V xy 1364 132` (the field opens focused), `$V type hevc`, and `$V wait "HEVC Test"`. The other three titles are gone. Run `$V shot search-library`.

## Gotchas

- Both search buttons are icons with no text, so OCR can't find them. Use the coordinates.
- Results refresh after a short pause in typing. Wait for the text instead of taking a screenshot right after `type`.
