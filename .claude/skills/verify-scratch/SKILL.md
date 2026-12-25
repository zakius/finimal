---
name: verify-scratch
description: "Model-checks finimal's on-disk scratch (Scratch.kt, ScratchServer.kt) with TLA+: entries for one key shut down and created again, their filler threads, ScratchServer reads, and Scratch.delete, under every interleaving. Use when a change touches Scratch.kt or ScratchServer.kt, adds or changes a caller of Scratch.delete or Scratch.entry (eviction, clearBuffer and download deletion in Media.kt or DesktopMedia.kt), or when asked whether a scratch race can delete or damage bytes in use, or make a read or a fetch loop forever."
---

# Verify the scratch

The scratch keeps server files on disk in chunks that streaming, buffering and downloads share (the class comment in `Scratch.kt`). Entries for one key come and go. `delete` shuts an entry down and removes its folder, and the next `entry(key)` creates a new entry on the same folder while the old entry's filler thread can still run. This skill checks these promises under every order of steps, with the TLC model checker:

- **Older entries keep out.** Once a newer entry exists for a key, no step done for an older entry truncates, replaces, renames or deletes a file that the newer entry created or took over. An older entry's step is its filler's or store thread's, or a `delete` that read the map before the newer entry existed. Harm when broken: a part or chunk that the player or a download relies on is emptied, deleted or moved half-written, so a read fails or the cache keeps a corrupt chunk.
- **Delete spares open bytes.** `delete(key)` removes no chunk or part while a reader, buffer or download has the key open (`Scratch.kt:103`). Harm: the reader finds a chunk marked present that is gone.
- **Chunks don't mix.** A stored chunk holds all its bytes, each at its own offset, from one version of the server's file, also when several requests filled it out of order: a reader's from the byte it wants, another for the gap before it, a third after a broken connection. Harm: corrupt video in the cache or a finished download, which nothing fetches again.
- **Parts hold what the entry believes.** Every byte range an entry records for a part is in its file, from the recorded version. Harm: a reader gets a gap's zeros as video.
- **No part gets stuck.** A whole part becomes a chunk or is dropped. Harm: no request comes back to it, so a download never ends.
- **Everything ends.** Every read call returns data, end of file or an exception, and `fill()` never sends the same request again because the last answer stored nothing. Harm: a thread spins at full CPU forever, or the app requests the same range from the server in a loop.

The model is `Scratch.tla` in this folder. It is a hand-written mirror of the Kotlin code, so it is only as true as its last confirmation against the code (see Coverage). Tests cannot reach these cases: each needs one thread to pause at an exact statement while other threads delete the key or open it again.

## Run it

From the repo root:

```
.claude/skills/verify-scratch/run.sh
```

About 5 minutes. It needs Java 11 or newer: `java` on PATH, `JAVA=/path/to/bin/java`, or `~/toolchain/jdk-*/bin/java`. The first run downloads tla2tools.jar v1.7.4, the latest stable release, to `~/.cache/finimal-formal/` (override with `FINIMAL_FORMAL_CACHE`) and checks its pinned SHA-256. Each run writes TLC's full output to a new folder under `build/formal/` in the repo and prints its path. TLC runs with a fixed fingerprint, one worker (four for a run whose baseline is that the check holds) (`-fp 0`), and liveness checked once at the end (`-lncheck final`), so every run finds the same counterexample.

Each line of output is one TLC run, from the table at the top of `run.sh`:

- `ok`: the check holds in every reachable state within the bounds.
- `known`: TLC's counterexample is the recorded one, step for step. It is a replay of a race that a past commit fixed.
- `CHANGE`: the result differs from the baseline: a check that held now fails, a recorded counterexample changed, or a replay passes. The exit code is 1.
- `DRIFT` (printed first): a covered file no longer matches its hash in Coverage, in a commit or in the working tree. It names the commit to diff against. A clean result means nothing until you do step 2 below. A run that matches the baseline exits 3 while drift remains. Exit 2 is a tooling problem (no Java, a bad jar, TLC did not finish).

| Run | Checks | Delete callers | Baseline |
| --- | --- | --- | --- |
| `all` | every invariant | all | holds |
| `reads-return` | `ReadsReturn` | all | holds |
| `changes-evict` | every invariant, `ServerChanges` | evict | holds |
| `changes-2` | every invariant, `ServerChanges`, 2 chunks, 1 entry | all | holds |
| `changes-2-near` | the same with `Near`=1 | all | holds |
| `range-ignored` | every invariant, server ignores Range, 2 chunks, 1 entry | all | holds |
| `5beae1e-delete-race` | `DeleteSparesOpen`, `PreFixDeleteUnlocked` | evict | fails (replay) |
| `5beae1e-busy-loop` | `ReadsReturn`, `PreFixDeleteUnlocked`, `PreFixNoDeadline`, 1 entry | all | fails (replay) |
| `5beae1e-old-filler` | `OldFillerLeavesParts`, `PreFixNoGoneCheck` | evict | fails (replay) |
| `5beae1e-retry-deadline` | `ReadsReturn`, `PreFixNoDeadline`, `PreFixDeleteNoRecheck`, 1 entry | all | fails (replay) |
| `5beae1e-range-loop` | `NoRequestLoop`, `PreFixNoSkip`, server ignores Range, 2 chunks, 1 entry | all | fails (replay) |
| `delete-recheck` | `DeleteSparesOpen`, `PreFixDeleteNoRecheck` | all | fails (replay) |
| `open-unlocked` | `OldFillerNeverOverwrites`, `PreFixOpenUnlocked` | evict | fails (replay) |
| `kept-no-version` | `ChunksNotMixed`, `ServerChanges`, `PreFixNoVersionCheck` | all | fails (replay) |
| `stays-exact` | `NoRequestLoop`, `PreFixStaysExact`, server ignores Range, 2 chunks, 1 entry | all | fails (replay) |
| `length-no-gone` | `OlderEntryKeepsOut`, `PreFixLengthNoGone` | evict | fails (replay) |

The invariants are `TypeOK`, `OlderEntryKeepsOut`, `OldFillerLeavesParts`, `OldFillerNeverOverwrites`, `DeleteSparesOpen`, `ChunksNotMixed`, `PartsHoldTheirBytes`, `NoStuckPart`, `FewParts` and `NoRequestLoop`.

`ServerChanges` lets the file on the server be replaced once by one of the same length, and lets any response ignore Range or start at another byte than the one asked for. `Near` is how many half chunks a response may run through before a wanted byte. `MaxParts` is 1, so a second part already makes the filler drop one.

"evict" sets `DeleteFindsEntry`: `delete` runs only while the key has an entry in the map, as in `evict()`, which calls `entry(key)` for every key before it deletes (`Media.kt:693-704`, `DesktopMedia.kt:91-98`). "all" adds `clearBuffer()` and `removeDownloadBytes()`, which can call `delete` for a key with no entry.

The replay runs each put back a race that a commit fixed, with `PreFix*` constants. They must keep failing with their recorded counterexample. If one passes, the model can no longer see that race: treat it as a modeling error and fix the model. Never set a `PreFix*` constant in `Scratch.cfg`.

- `5beae1e-delete-race` and `5beae1e-busy-loop`: `delete` ran `deleteRecursively` after leaving the lock (`PreFixDeleteUnlocked`), so an `entry(key)` in between created an entry that counted the chunks being deleted as present. With the retry that had no deadline (`PreFixNoDeadline`), its reader spun forever. The recorded trace of `5beae1e-busy-loop` reaches the same end through a part that the late deletion took: the reader retries in one state forever, so the trace has no way back.
- `5beae1e-old-filler`: a shut-down filler renamed or deleted a part without checking `gone` (`PreFixNoGoneCheck`, `Scratch.kt:603`, `:660`, `:823`), so it hit the part of the newer entry for the same key.
- `5beae1e-retry-deadline`: the retry after `NoSuchFileException` or `AccessDeniedException` did not check its deadline (`PreFixNoDeadline`, `:434`). A chunk vanishing under a reader made the reader spin forever. The model's only way to make one vanish is the race `delete-recheck` replays, so this run needs `PreFixDeleteNoRecheck` too.
- `5beae1e-range-loop`: for a server that ignores Range, `fetch` returned at the first unwanted chunk instead of skipping to the target (`PreFixNoSkip`, `:755`), so `fill` sent the same request again at once, over and over.
- `delete-recheck`: `delete` did not check that `entries[key]` was still the entry it read (`PreFixDeleteNoRecheck`, `:111`). `clearBuffer()` or `removeDownloadBytes()` called `delete(key)` for a key with no entry, so `delete` skipped `release`. Between its two `synchronized` blocks, the player's request called `entry(key)`, which created an entry that found chunk 0 in the folder and marked it present, and then `demand()`. Then `delete` removed that entry from the map and deleted the folder, and the entry was never shut down. Its reader found chunk 0 marked present, the open threw `NoSuchFileException`, and `readInternal` retried without waiting until its deadline, 20 s for the server (`ScratchServer.kt:24`). The filler never fetched chunk 0 again, and the next `entry(key)` made a second live entry on the same folder, whose filler could rename or delete the first entry's parts.
- `open-unlocked`: the filler opened the part after leaving the lock in which it chose chunk i, with no `gone` check (`PreFixOpenUnlocked`, `:768`). Filler 1 chose chunk 0 and stalled. The request closed its demand, `delete` shut entry 1 down and deleted the folder, and a new request created entry 2, whose filler created the folder again and opened part 0. Filler 1 then opened part 0 and truncated entry 2's bytes. A part is no longer truncated when it is opened, so today this would write over them.
- `kept-no-version`: a prototype of the kept part, never released, continued it without comparing the file's version (`PreFixNoVersionCheck`, `:751`). A file replaced by one of the same length between the break and the next request gave a chunk with the old file's start and the new file's end.
- `stays-exact`: never released. Readers kept asking for the byte they want (`PreFixStaysExact`, `:609`) from a server that ignores Range. Its bytes can't be kept with a gap before them, so the reader sent the same request over and over.
- `length-no-gone`: the length block did not check `gone` (`PreFixLengthNoGone`, `:715`). Filler 1's response headers arrived just before `delete` shut entry 1 down. Entry 2 was created and its filler wrote the length file, and then filler 1 created the folder again and replaced the length file. The value was the same, but two `writeAtomically` calls on `length.tmp` at once could fail one of them, and with no entry 2 it left a folder with only a length file.

Read every counterexample with the pstack **statechart** skill (`/pstack:statechart`). It tells each invariant violation as its shortest path in plain words, and with a fixed model it shows which violations a change fixes. For `ReadsReturn`, a property, it points to TLC's loop; `run.sh` writes the loop's way back as `Action->N`, which returns to state N. TLC's raw trace names each step's action; the Coverage table maps the names to code.

## Check a change

1. Run `run.sh` on the change.
2. If it prints `DRIFT`, run the `git diff` it names for each file. For each changed line, find the model action in Coverage. If the change alters what that step does, edit the action to match. Keep one action per indivisible step of the code: a step ends where the code leaves a `synchronized` block or does network or file I/O outside one. Give each condition a `\* :line` comment (`Scratch.kt`) or `\* ScratchServer.kt:line`. A new path that creates, truncates, renames or deletes a file under the key's folder, or that changes `gone`, `present`, `writing` or the demands, needs its own action. Removing a check from the code means removing the same condition from its action, not setting a `PreFix*` constant.
3. Run again and read each `CHANGE`:
   - Walk the trace step by step against the code. If a step cannot happen in the code (a lock the model misses, an order the code forces), it is a modeling error. Fix the model and cite the line that forbids the step. Never weaken a check, and never shrink the bounds to make a run pass.
   - If every step can happen, it is a real bug. Report it as a story in the code's words (which thread, which entry, which file) and change nothing to hide it.
   - Record a real bug as a baseline in `run.sh` and under Known findings below. A fix should turn its runs to `ok`: set those baselines to `pass`, and add a `PreFix*` constant and a replay run that puts the bug back and fails with the recorded counterexample.
4. When the model describes the code again, run `run.sh --confirm`. It runs everything and, only if every run matches its baseline, rewrites the hashes below. Update the line numbers in Coverage and in the model's comments first. Do not confirm only because the runs match: a stale model matches too.

## Coverage

| Model | Code (`core/src/main/kotlin/finimal/core/`) |
| --- | --- |
| `Lookup` | `Scratch.entry` (`Scratch.kt:94-97`), `Entry` init (`:154-159`, `:215-225`); `ScratchServer.kt:109-113` |
| `Demand` | `Entry.demand` (`:288-304`), `wake` (`:313-321`); `ScratchServer.kt:117-121` |
| `ReadFind`, `ReadPart`, `ReadFail`, `ReadOpen`, `ReadRetry`, `Tick` | `readInternal` (`:388-421`, `:423-428`, `:429-436`), with `awaitLength` (`:444-456`) folded in; `ScratchServer.kt:124-153` |
| `ReadNext`, `Close` | `ScratchServer.kt:122`, `:161`; `Demand.moveTo` (`:143-147`), `drop` (`:306-310`) |
| `HangUp` | `ScratchServer.kt:65-85`, `:123`; `drop` (`:306-310`) |
| `DelLookup`, `DelRefused`, `DelRelease`, `DelRemove`, `DelFiles` | `Scratch.delete` (`:104-123`), `release` (`:327-331`), `shutDown` (`:334-340`) |
| `FirstMissing`, `Target`, `IsNear`, `Pick`, `FillerExit` | `firstMissing` (`:268-281`), `computeTarget` (`:511-532`), `isNear` (`:324`), `fill` (`:538-541`, `:543`), the call in `fetch` (`:687-697`) |
| `HeaderArrives`, `CallFails` | `fetch` (`:697-712`, `:713-735`, `:736`), `fill`'s catch (`:575-577`) |
| `FetchEnds`, `DropStale`, `StartWrite`, `SkipAhead`, `SkipFails`, `StopFetch` | the top of `fetch`'s loop (`:742`, `:748-772`), `startOver` (`:608-612`), `newPart` (`:617-623`), `Part` |
| `OpenFails` | `fill`'s `StorageError` catch (`:554-566`); `OpenPart` only with `PreFixOpenUnlocked` |
| `WriteHalf`, `BodyFails`, `EndWrite`, `HandOff` | `fetch` (`:799-813`, `:817-820`, `:821-831`) |
| `Store` | `store` (`:659-672`), `throwSyncFailure` (`:644-648`) |
| `Finally`, `BodyBreaks` | `fill`'s finally (`:579-585`), `backOff` (`:634`), `endPart` (`:594-599`), `dropPart` (`:601-605`) |
| `Replace` | the server, not the app |

Callers that decide `DeleteFindsEntry` (not hashed; re-read them when they change): `evict`, `clearBuffer` and `removeDownloadBytes` in `app/src/main/kotlin/com/zakius/finimal/Media.kt`, and `evict` and `clearBuffer` in `desktop/src/main/kotlin/com/zakius/finimal/desktop/DesktopMedia.kt`.

Hashes of the covered files when the model was last confirmed against them (`run.sh --confirm` rewrites this block):

```sha256
6a8a0b651ffd88dabc3c42280b9a7978a75e88fb8295298b0e51e2e12d1d549d  core/src/main/kotlin/finimal/core/Scratch.kt
0d1e5a17763037c4b81021c80fb50064b1d66807586cf0e15bd6bb07fd81a42f  core/src/main/kotlin/finimal/core/ScratchServer.kt
```

## Known findings

None.

## What the model leaves out

- Bounds: one key, one chunk (two in the `changes-2` and `range-ignored` runs), up to two entries per run (one in the runs with two chunks, `5beae1e-busy-loop` and `5beae1e-retry-deadline`), one ScratchServer request at a time, one `delete` call at a time. The disk starts empty, or with a length file and any set of chunks from an earlier run.
- One demand per entry, a reader's. The player, a buffer and a download on the same entry at once are not modeled, and neither are `prewarmRead`, `download()` or `startBuffer`, which only open and close demands. A reader that starts at a chunk's start stands in for a buffer filling a gap. With two readers in one chunk, a part can be dropped and another one begin after the first reader's byte; so `readInternal` opens a part under the lock, and no run replays what happens otherwise.
- The cache in `target()`: the model computes the target afresh. Every change of `parts`, `exact`, `demands` or `syncing` must call `invalidateTarget`. A missing call once made a fetch loop forever, which `ScratchTest` found and this model can't.
- `backOff`'s wait and `error` (a reader that fails because of it is `ReadFail` after `Tick`), network errors before the first byte, HTTP status errors, `WrongFile`, a 206 without a version (treated like a 200, except that it starts at the wanted chunk), and a file replaced by one of another length. Bytes of two versions in different chunks are possible, as the code compares versions only within a chunk. `StorageError` makes the entry fail at once: `onStorageFull()` is taken to free nothing, `lowSpace` is folded into `fatal`, and the parts it drops stay.
- That the filler stops once nobody wants anything. No property says so: a skip over gigabytes that never looked at the target again once passed every check. `ScratchTest` covers it (`aPlayerThatClosesStopsTheSkipToItsByte`).
- Which part `newPart` drops: any that the reader isn't in, where the code drops the oldest.
- Disk semantics are Linux's: deleting or renaming an open file works, and `renameTo` replaces an existing chunk. Windows sharing rules (`AccessDeniedException` while a delete is pending) appear only as an open that fails, like a missing file. A folder's rename to trash (or, when that fails, its `deleteRecursively`), and `writeAtomically` are each one step. A chunk is written in two halves. A reader starts, and a connection breaks, only at the start of one.
- `Scratch.close()` (switching storage), `keys()`, `touch()`, the eviction order and the `playing` key.
- Assumed: an HTTP response that arrived before a cancel is processed (the model lets `HeaderArrives` run after a cancel), and a body read on a cancelled call may throw or still return bytes.
